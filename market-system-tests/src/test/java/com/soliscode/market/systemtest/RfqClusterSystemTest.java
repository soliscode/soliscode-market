/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.ResumingOrderEntryClient;
import com.soliscode.market.test.fix.ResumingOrderEntryClient.Message;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0614 (ADR 066): RFQ on a cluster of its own, three `rfq-member`s in an orchestrated Topology C, the
/// session process (gateway 1) its producer. Each test opens two RFQs: one that a dealer quotes, and one that
/// no dealer quotes, whose quote window then expires on its own timer (6 s, "No tradeable quotes received").
///
/// - **The leader lost, planned** (its agent stops it) **and unplanned** (`kill -9`; its agent starts it again
///   later): the unquoted RFQ's window expires at the time it would have, on the new leader (not before its
///   deadline, and within the election's few seconds of it); the quoted RFQ's acknowledged quote is shown and
///   trades; the participants' FIX sessions are the gateway's and stay logged on, with no Logout.
/// - **The whole RFQ cluster restarted** (every member stopped, then deployed again): the open RFQs are
///   restored from the log with their timers; the quoted one trades.
@Tag("system")
class RfqClusterSystemTest {

    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration LISTEN_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String VENUE = "TESTMARKET";
    private static final String REQUESTER = "ARTIORCCLIENT1";
    private static final String DEALER = "ARTIORCCLIENT2";
    private static final long WINDOW_MS = 6_000L;
    /// How late an expiry may be after a leader is lost: the heartbeat timeout (2 s) and an election.
    private static final long ELECTION_SLACK_MS = 8_000L;
    private static final String[] MEMBERS = {"host-1:rfq-member", "host-2:rfq-member", "host-3:rfq-member"};
    private static final List<String> VENUE_PROCESSES;

    static {
        List<String> processes = new ArrayList<>(TopologyCSystemTest.VENUE_PROCESSES);
        processes.addAll(List.of(MEMBERS));
        VENUE_PROCESSES = List.copyOf(processes);
    }

    private final Path workDir = Path.of("/tmp/rfq-cluster-orchestrated");
    private @Nullable MediaDriver mediaDriver;
    private @Nullable OrchestratorProcessFixture orchestrator;
    private final List<ResumingOrderEntryClient> clients = new ArrayList<>();
    private Map<String, Long> pids = Map.of();
    private int orderEntryPort;

    @BeforeEach
    void setUp() throws Exception {
        OrchestratedVenue.cleanWorkDir(workDir);
        MediaDriver driver = OrchestratedVenue.launchDriver("rfq-cluster");
        mediaDriver = driver;
        orderEntryPort = SharedPortAllocator.allocate();
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, overlay(OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(),
            driver.aeronDirectoryName())));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", "topology-c-rfq.yaml"))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .coordinatorPort(SharedPortAllocator.allocate())
            .agentHost("host-1", SharedPortAllocator.allocate())
            .agentHost("host-2", SharedPortAllocator.allocate())
            .agentHost("host-3", SharedPortAllocator.allocate())
            .coordinatorProperty("market.orchestrator.coordinator.aeron-base-port",
                String.valueOf(OrchestratedVenue.aeronBasePort()))
            .coordinatorProperty("market.orchestrator.coordinator.transport-root", transportRoot().toString())
            .start();
        orchestrator = fixture;
        OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
        pids = OrchestratedVenue.pids(fixture, VENUE_PROCESSES);
        OrchestratedVenue.awaitListening(orderEntryPort, LISTEN_TIMEOUT);
    }

    @AfterEach
    void tearDown() {
        clients.forEach(ResumingOrderEntryClient::close);
        OrchestratorProcessFixture fixture = orchestrator;
        if (fixture != null) {
            OrchestratedVenue.stopAll(fixture, VENUE_PROCESSES);
            fixture.close();
        }
        // A process whose agent did not stop it (one killed and started again has a new pid) is killed here.
        pids.values().forEach(OrchestratedVenue::kill);
        MediaDriver driver = mediaDriver;
        if (driver != null) {
            driver.close();
        }
    }

    @Test
    @DisplayName("when rfq's leader is stopped open rfqs go on: a timer expires on time and a quote trades")
    void whenRfqsLeaderIsStoppedOpenRfqsGoOn() {
        Venue venue = logOn();
        Open quoted = venue.openQuoted();
        Open unquoted = venue.openUnquoted();
        int leader = awaitRfqLeader();
        OrchestratedVenue.stopProcess(fixture(), "host-" + (leader + 1), "rfq-member");

        venue.assertExpiresOnTime(unquoted);
        venue.assertTrades(quoted);
        venue.assertStillLoggedOn();
    }

    @Test
    @DisplayName("when rfq's leader is killed open rfqs go on: a timer expires on time and a quote trades")
    void whenRfqsLeaderIsKilledOpenRfqsGoOn() {
        Venue venue = logOn();
        Open quoted = venue.openQuoted();
        Open unquoted = venue.openUnquoted();
        int leader = awaitRfqLeader();
        Long pid = pids.get(MEMBERS[leader]);
        assertThat(pid).as("the leader's pid").isNotNull();
        OrchestratedVenue.kill(pid);

        venue.assertExpiresOnTime(unquoted);
        venue.assertTrades(quoted);
        venue.assertStillLoggedOn();
    }

    @Test
    @DisplayName("a restart of the whole rfq cluster restores the open rfqs from its log and one then trades")
    void aRestartOfTheWholeRfqClusterRestoresTheOpenRfqs() throws IOException {
        Venue venue = logOn();
        Open quoted = venue.openQuoted();
        OrchestratorProcessFixture fixture = fixture();
        for (final String member : MEMBERS) {
            String[] parts = member.split(":");
            OrchestratedVenue.stopProcess(fixture, parts[0], parts[1]);
        }
        LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(2));
        OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture,
            List.of("rfq-member")), DEPLOY_TIMEOUT);
        pids = OrchestratedVenue.pids(fixture, VENUE_PROCESSES);
        awaitRfqLeader();

        venue.assertTrades(quoted);
        venue.assertStillLoggedOn();
    }

    // --- the venue ------------------------------------------------------------------------------------------

    private record Open(String quoteReqId, String venueRfq, long openedAtMs) {
    }

    private Venue logOn() {
        ResumingOrderEntryClient requester = new ResumingOrderEntryClient(REQUESTER, VENUE);
        ResumingOrderEntryClient dealer = new ResumingOrderEntryClient(DEALER, VENUE);
        clients.add(requester);
        clients.add(dealer);
        for (final ResumingOrderEntryClient c : List.of(dealer, requester)) {
            assertThat(c.connect("localhost", orderEntryPort, true, TIMEOUT)).as(c + " logs on").isTrue();
        }
        // The dealer is invited only once RFQ's cluster has its logon.
        LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(1));
        return new Venue(requester, dealer);
    }

    private final class Venue {
        private final ResumingOrderEntryClient requester;
        private final ResumingOrderEntryClient dealer;

        Venue(final ResumingOrderEntryClient requesterArg, final ResumingOrderEntryClient dealerArg) {
            this.requester = requesterArg;
            this.dealer = dealerArg;
        }

        Open openQuoted() {
            Open open = open();
            QuoteEncoder quote = new QuoteEncoder();
            String dealerQuote = "DQ-" + id();
            quote.quoteReqID(open.venueRfq());
            quote.quoteID(dealerQuote);
            quote.instrument().symbol("AAPL");
            quote.bidPx(10L, 0);
            quote.offerPx(11L, 0);
            quote.orderQtyData().orderQty(100L, 0);
            quote.quoteType(1);
            dealer.send(quote);
            assertThat(dealer.awaitMessage(m -> "AI".equals(m.msgType())
                && dealerQuote.equals(field(m, FixTags.QUOTE_ID)), TIMEOUT)).as("the quote is acknowledged")
                .isNotNull();
            return open;
        }

        Open openUnquoted() {
            return open();
        }

        private Open open() {
            String quoteReqId = "QR-" + id();
            QuoteRequestEncoder request = new QuoteRequestEncoder();
            request.quoteReqID(quoteReqId);
            QuoteRequestEncoder.RelatedSymGroupEncoder sym = request.relatedSymGroup(1);
            sym.instrument().symbol("AAPL");
            sym.side('1');
            sym.orderQtyData().orderQty(100L, 0);
            long sent = System.currentTimeMillis();
            requester.send(request);
            Message ack = requester.awaitMessage(m -> "AI".equals(m.msgType())
                && quoteReqId.equals(field(m, FixTags.QUOTE_REQ_ID)) && "0".equals(field(m, 297)), TIMEOUT);
            assertThat(ack).as("the RFQ is accepted").isNotNull();
            String venueRfq = ack.view().getString(FixTags.QUOTE_ID);
            assertThat(dealer.awaitMessage(m -> "R".equals(m.msgType())
                && venueRfq.equals(field(m, FixTags.QUOTE_REQ_ID)), TIMEOUT)).as("the dealer is invited")
                .isNotNull();
            return new Open(quoteReqId, venueRfq, sent);
        }

        /// The unquoted RFQ's window expires on its own timer: not before its deadline, and within the
        /// election's slack after it.
        void assertExpiresOnTime(final Open open) {
            Message expired = requester.awaitMessage(m -> "AI".equals(m.msgType())
                && open.quoteReqId().equals(field(m, FixTags.QUOTE_REQ_ID)) && "7".equals(field(m, 297)),
                Duration.ofMillis(WINDOW_MS + ELECTION_SLACK_MS + 10_000L));
            long at = System.currentTimeMillis();
            assertThat(expired).as("the unquoted RFQ's window expires").isNotNull();
            assertThat(at - open.openedAtMs()).as("not before its window, nor long after")
                .isBetween(WINDOW_MS - 500L, WINDOW_MS + ELECTION_SLACK_MS);
        }

        /// The quoted RFQ's quote is shown once its window closes, and a hit on it trades: both legs filled.
        void assertTrades(final Open open) {
            Message shown = requester.awaitMessage(m -> "S".equals(m.msgType())
                && (open.venueRfq().equals(field(m, FixTags.QUOTE_REQ_ID))
                    || open.quoteReqId().equals(field(m, FixTags.QUOTE_REQ_ID))),
                Duration.ofMillis(WINDOW_MS + 30_000L));
            assertThat(shown).as("the acknowledged quote is shown").isNotNull();
            String hitId = "HIT-" + id();
            QuoteResponseEncoder hit = new QuoteResponseEncoder();
            hit.quoteRespID(hitId);
            hit.quoteID(shown.view().getString(FixTags.QUOTE_ID));
            hit.quoteRespType(1);
            hit.instrument().symbol("AAPL");
            hit.side('1');
            hit.orderQtyData().orderQty(100L, 0);
            requester.send(hit);
            assertThat(requester.awaitMessage(m -> "8".equals(m.msgType()) && "F".equals(field(m, 150))
                && hitId.equals(field(m, FixTags.CL_ORD_ID)), TIMEOUT)).as("the requester's fill; it has %s",
                summary(requester)).isNotNull();
            assertThat(dealer.awaitMessage(m -> "8".equals(m.msgType()) && "F".equals(field(m, 150)), TIMEOUT))
                .as("the dealer's fill").isNotNull();
        }

        /// The participants' sessions are the gateway's: RFQ's leader loss logs no one out.
        void assertStillLoggedOn() {
            assertThat(requester.messages()).noneMatch(m -> "5".equals(m.msgType()));
            assertThat(dealer.messages()).noneMatch(m -> "5".equals(m.msgType()));
        }
    }

    // --- helpers ----------------------------------------------------------------------------------------------

    private Path transportRoot() {
        return workDir.resolve("transport");
    }

    private OrchestratorProcessFixture fixture() {
        OrchestratorProcessFixture fixture = orchestrator;
        assertThat(fixture).isNotNull();
        return fixture;
    }

    /// RFQ's leader, from the members' role files (`<transportRoot>/rfq-cluster/member-<id>/role`).
    private int awaitRfqLeader() {
        long deadline = System.nanoTime() + DEPLOY_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (int id = 0; id < MEMBERS.length; id++) {
                Path role = transportRoot().resolve("rfq-cluster").resolve("member-" + id).resolve("role");
                try {
                    if (Files.exists(role) && "LEADER".equals(Files.readString(role).trim())) {
                        return id;
                    }
                } catch (final IOException e) {
                    // Being replaced: read it again.
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        throw new IllegalStateException("no RFQ cluster leader within " + DEPLOY_TIMEOUT);
    }

    /// A client's messages, each as its type, ExecType (150) and Text (58), for a failure's message.
    private static List<String> summary(final ResumingOrderEntryClient client) {
        return client.messages().stream().map(m -> m.msgType() + "/" + field(m, 150) + "/" + field(m, 58)).toList();
    }

    private static String field(final Message m, final int tag) {
        return m.view().isSetField(tag) ? m.view().getString(tag) : "";
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /// The orchestrated overlay with RFQ on: a requester's firm and a dealer's, AAPL traded on the book and by
    /// RFQ, a 6 s quote window, a 10 s risk-answer timeout (T-0629), RFQ's cluster electing a new leader 2 s after
    /// the last heartbeat.
    private static String overlay(final String base) {
        String rfq = String.join("\n",
            "  rfq:",
            "    enabled: true",
            "    max-concurrent-rfqs: 16",
            "    max-dealers: 8",
            "    quote-window: { timer-seconds: " + WINDOW_MS / 1000 + " }",
            "    execution-mode: EXPLICIT",
            "    selection-timeout-seconds: 0",
            "    max-concurrent-rfqs-per-requester-instrument: 0",
            "    quote-type: { default-value: TRADEABLE }",
            // After a restart of the whole cluster the gateway's copy of RFQ's output may take seconds to read
            // again, and a risk check waits for it (T-0629).
            "    risk: { answer-timeout: 10s }",
            "    cluster: { leader-heartbeat-timeout-ms: 2000 }");
        String firms = String.join("\n",
            "  firms:",
            "    - name: \"RFQ Requester Firm\"",
            "      id: 1",
            "      smp-enabled: false",
            "      sessions:",
            "        - target-comp-id: " + REQUESTER,
            "          heartbeat-interval: 30",
            "          cancel-on-disconnect: false",
            "          allowed-instruments: \"*\"",
            "    - name: \"RFQ Dealer Firm\"",
            "      id: 2",
            "      smp-enabled: false",
            "      sessions:",
            "        - target-comp-id: " + DEALER,
            "          heartbeat-interval: 30",
            "          cancel-on-disconnect: false",
            "          allowed-instruments: \"*\"");
        String withRfq = base.replace("  rfq: { enabled: false }", rfq)
            .replace("    quote-management: []", "    quote-management: [QUOTE_STATUS_REQUEST, RFQ]")
            .replace("      shard: 0\n", "      shard: 0\n      trading-mode: BOTH\n");
        int start = withRfq.indexOf("\n  firms:") + 1;
        int end = withRfq.indexOf("\n  sessions:", start) + 1;
        assertThat(start).as("the overlay's firms").isPositive();
        return withRfq.substring(0, start) + firms + "\n" + withRfq.substring(end);
    }
}
