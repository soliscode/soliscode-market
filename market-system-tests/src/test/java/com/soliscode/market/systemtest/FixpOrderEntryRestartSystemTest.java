/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.fixp.FixpAcceptor;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fixp.FixpOrder;
import com.soliscode.market.test.fixp.FixpReceived;
import com.soliscode.market.test.fixp.FixpReceived.Kind;
import com.soliscode.market.test.fixp.FixpTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 RTX-6 (design §3.6, §10; T-0434): on Topology B, a FIXP session survives a venue
/// restart between its disconnect and its reconnect. The standard client ([FixpTestClient]) rests an
/// order and disconnects; a counterparty fills it, so the fill is stored for the absent session; the
/// venue stops and starts again on the same logs and session path. The client re-establishes its
/// session id: the venue's numbers continued (the fill stored once, though the restarted poller's
/// catch-up routes its event again), the fill is recovered by retransmission, and the client's
/// applied number is still a duplicate.
///
/// Programmatic contexts, as [PersistenceRestartSystemTest]'s: the `restart-test` profile with the
/// `restart-test-fixp` overlay.
@Tag("system")
class FixpOrderEntryRestartSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String SYMBOL = "AAPL";
    private static final String CLIENT = "RCFXPCLIENT1";
    private static final String COUNTERPARTY = "RCFXPCPTY";

    @Test
    @DisplayName("RTX-6: numbers, stored reports and the applied numbers survive a venue restart")
    void aSessionSurvivesARestart() throws Exception {
        Path dir = Files.createTempDirectory("rc-fixp-restart-");
        UUID sessionId = UUID.randomUUID();
        String buy = id();
        long lastSeen;
        long nextOut;

        ConfigurableApplicationContext ctx1 = startContext(dir);
        try {
            ctx1.getBean(MarketStateManager.class).open();
            FixpTestClient client = client(ctx1, CLIENT);
            assertThat(client.negotiate(sessionId, TIMEOUT).kind()).isEqualTo(Kind.NEGOTIATION_RESPONSE);
            assertThat(client.establish(FixpTestClient.DEFAULT_KEEPALIVE_MILLIS, 1L, TIMEOUT).kind())
                    .isEqualTo(Kind.ESTABLISHMENT_ACK);
            assertThat(client.newOrder(FixpOrder.limit(buy, SYMBOL, '1', 4, "10"))).isEqualTo(1L);
            lastSeen = client.awaitExecutionReport(buy, '0', TIMEOUT).seqNo();
            nextOut = client.nextOutSeqNo();
            client.disconnect();
            assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();

            FixpTestClient seller = client(ctx1, COUNTERPARTY);
            seller.negotiateAndEstablish(TIMEOUT);
            String sell = id();
            seller.newOrder(FixpOrder.limit(sell, SYMBOL, '2', 4, "10"));
            seller.awaitExecutionReport(sell, 'F', TIMEOUT);
            assertThat(client.errors()).isEmpty();
            seller.close();
            // the precondition of "stored once": the fill is in the store before the stop, so that the
            // restarted poller's catch-up routes it again (an Establish names the next number, writes
            // nothing before it)
            FixpReceived before = reestablish(client, sessionId, nextOut);
            assertThat(before.getLong("nextSeqNo")).as("the fill stored before the stop").isEqualTo(lastSeen + 2L);
            client.disconnect();
            assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();
        } finally {
            ctx1.close();
        }

        ConfigurableApplicationContext ctx2 = startContext(dir);
        try {
            ctx2.getBean(MarketStateManager.class).open();
            FixpTestClient client = client(ctx2, CLIENT);
            // a new client object, as a member's process restarted too: its own numbers carried over
            FixpReceived ack = reestablish(client, sessionId, nextOut);
            assertThat(ack.getLong("nextSeqNo")).as("the fill stored once, after the order's report")
                    .isEqualTo(lastSeen + 2L);

            client.retransmitRequest(1L, lastSeen + 1L);
            client.await(m -> m.kind() == Kind.SEQUENCE, TIMEOUT);
            List<FixpReceived> retransmitted = client.matching(0, m -> m.kind() == Kind.EXECUTION_REPORT);
            assertThat(retransmitted).extracting(m -> m.get("execType")).containsExactly("0", "F");
            assertThat(retransmitted).extracting(FixpReceived::seqNo).containsExactly(lastSeen, lastSeen + 1L);
            assertThat(retransmitted).allSatisfy(m -> {
                assertThat(m.isFor(buy)).isTrue();
                assertThat(m.possRetrans()).isTrue();
            });

            // SEQ-3 across the restart: number 1 was applied, so other content under it is dropped
            client.disconnect();
            assertThat(client.awaitDisconnected(TIMEOUT)).isTrue();
            client.connect();
            FixpReceived rewound = client.establish(FixpTestClient.DEFAULT_KEEPALIVE_MILLIS, 1L, TIMEOUT);
            assertThat(rewound.kind()).isEqualTo(Kind.ESTABLISHMENT_ACK);
            int mark = client.mark();
            String resent = id();
            client.newOrder(FixpOrder.limit(resent, SYMBOL, '1', 1, "9"));
            String fresh = id();
            client.newOrder(FixpOrder.limit(fresh, SYMBOL, '1', 1, "9"));
            client.awaitExecutionReport(fresh, '0', TIMEOUT);
            assertThat(client.matching(mark, m -> m.isFor(resent))).as("the resend of 1, not applied").isEmpty();
            assertThat(client.errors()).isEmpty();
            client.close();
        } finally {
            ctx2.close();
        }
    }

    private static ConfigurableApplicationContext startContext(final Path dir) {
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test", "restart-test-fixp")
                .web(org.springframework.boot.WebApplicationType.NONE)
                .run("--market.order-entry.port=" + SharedPortAllocator.allocate(),
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.persistence.command-log-path=" + dir.resolve("commands"),
                        "--market.persistence.event-log-path=" + dir.resolve("events"),
                        "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                        "--market.persistence.session-path=" + dir.resolve("sessions"),
                        "--market.persistence.enabled=true");
    }

    private static FixpTestClient client(final ConfigurableApplicationContext ctx, final String compId) {
        VenueClock clock = ctx.getBean(VenueClock.class);
        return new FixpTestClient("127.0.0.1", ctx.getBean(FixpAcceptor.class).localPort(), compId)
                .clock(clock::nanos).connect();
    }

    /// Establishes the session id on this connection, its next number `nextSeqNo`, again while the
    /// restarted venue still recovers (`Venue recovering`).
    private static FixpReceived reestablish(final FixpTestClient client, final UUID sessionId, final long nextSeqNo) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        if (!client.isConnected()) {
            client.connect();
        }
        while (true) {
            // the id of the session to establish, without a Negotiate (a member's client keeps it)
            FixpReceived answer = client.establish(sessionId, FixpTestClient.DEFAULT_KEEPALIVE_MILLIS, nextSeqNo,
                    TIMEOUT);
            if (answer.kind() == Kind.ESTABLISHMENT_ACK || System.nanoTime() > deadline) {
                assertThat(answer.kind()).as("re-established: " + answer).isEqualTo(Kind.ESTABLISHMENT_ACK);
                return answer;
            }
            client.awaitDisconnected(TIMEOUT);
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
            client.connect();
        }
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
