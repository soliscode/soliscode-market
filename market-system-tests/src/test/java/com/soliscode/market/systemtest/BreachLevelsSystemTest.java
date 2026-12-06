/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.AdminRestTopologyASystemTest;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0587 (ADR 059) — breach levels in Topology A, where the one session process decides them, over the
/// FIX wire, with the firm's open-exposure limit changed at runtime through the admin REST (Rule CFG-3).
///
/// Firm 1 (`ARTIOACLIENT1`) has these levels of its open exposure:
///
/// - above 50 %: `throttle`, a gap of [#GAP], released by itself at or below 40 %;
/// - above 100 %: `reject-new`, released by an operator or a raised limit;
/// - above 110 %: `cancel-all`, released by an operator or a raised limit.
///
/// The test takes the firm's total past each in turn by lowering its limit, and checks each action and
/// each release: the throttle (refused inside the gap, admitted after it), its release once back under
/// 40 %, `reject-new`, `cancel-all` (its resting orders cancelled), the operator's release through
/// `POST /admin/breach-levels/firm/1/firm-open-exposure/release`, and the release by a raised limit.
/// A kill switch and its release over this REST are covered by [AdminKillSwitchRestTargetSystemTest].
class BreachLevelsSystemTest extends AdminRestTopologyASystemTest {

    private static final String API_KEY = "test-admin-secret-key";
    private static final String ACCEPTOR = "AMARKET";
    private static final String CLIENT = "ARTIOACLIENT1";
    private static final int FIRM = 1;
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration GAP = Duration.ofSeconds(1);
    /// A notional of one dollar ([com.soliscode.market.api.Notional]).
    private static final long DOLLAR = 10_000L;
    private static final String THROTTLED = "Breach level: firm 1 throttled";
    private static final String REFUSED = "Breach level: firm 1: new orders refused";
    private static final String PREFIX = "market.risk.breach-levels.firm-open-exposure";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final List<String> resting = new ArrayList<>();

    @Autowired
    private ConfigurableApplicationContext context;
    @Autowired
    private MarketStateManager marketStateManager;
    @Autowired
    private KillSwitchRegistry killSwitchRegistry;
    @Value("${market.order-entry.port}")
    private int orderEntryPort;

    private @Nullable ArtioFixTestClient client;
    private int sequence;

    @DynamicPropertySource
    static void breachLevels(final DynamicPropertyRegistry registry) {
        registry.add(PREFIX + "[0].at", () -> "50");
        registry.add(PREFIX + "[0].action", () -> "throttle");
        registry.add(PREFIX + "[0].gap", () -> GAP.toMillis() + "ms");
        registry.add(PREFIX + "[0].release", () -> "auto");
        registry.add(PREFIX + "[0].release-below", () -> "40");
        registry.add(PREFIX + "[1].at", () -> "100");
        registry.add(PREFIX + "[1].action", () -> "reject-new");
        registry.add(PREFIX + "[1].release", () -> "operator");
        registry.add(PREFIX + "[2].at", () -> "110");
        registry.add(PREFIX + "[2].action", () -> "cancel-all");
        registry.add(PREFIX + "[2].release", () -> "operator");
        // The firm's limit is a RISK_ADMIN's to change.
        registry.add("market.admin.rest.roles[0]", () -> "VENUE_OPERATOR");
        registry.add("market.admin.rest.roles[1]", () -> "RISK_ADMIN");
    }

    @BeforeAll
    void startMarketAndClient() {
        marketStateManager.open();
        if (autowiredMediaDriver == null) {
            throw new IllegalStateException("MediaDriver missing from context");
        }
        ArtioFixTestClient started = new ArtioFixTestClient("localhost", orderEntryPort, CLIENT, ACCEPTOR,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, autowiredMediaDriver.aeronDirectoryName());
        started.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        started.start();
        ArtioVenueSessions.awaitAcquired(context, ACCEPTOR, CLIENT, Duration.ofSeconds(10));
        client = started;
    }

    @AfterAll
    void stopClient() {
        if (client != null) {
            client.stop();
        }
    }

    @Test
    @DisplayName("each breach level acts as the firm's total passes it, and each is released by its own rule")
    void eachBreachLevelActsAndIsReleasedByItsOwnRule() throws Exception {
        setFirmLimit(10_000);
        for (int i = 0; i < 4; i++) {
            assertThat(order(10).getChar(FixTags.EXEC_TYPE)).as("resting order %d, of $500", i).isEqualTo('0');
        }
        LockSupport.parkNanos(GAP.toNanos());

        // $2,000 of $3,500 (57 %): throttle. One order per gap.
        setFirmLimit(3_500);
        awaitAction(BreachAction.THROTTLE);
        assertThat(order(1).getChar(FixTags.EXEC_TYPE)).as("the first since the gap").isEqualTo('0');
        assertThat(text(order(1))).as("inside the gap").isEqualTo(THROTTLED);
        LockSupport.parkNanos(GAP.plusMillis(200).toNanos());
        assertThat(order(1).getChar(FixTags.EXEC_TYPE)).as("after the gap").isEqualTo('0');

        // Two orders cancelled: $1,100 of $3,500 (31 %), at or below 40 %: the throttle ends by itself.
        cancel(resting.get(0));
        cancel(resting.get(1));
        awaitAction(BreachAction.NONE);
        assertThat(order(1).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        assertThat(order(1).getChar(FixTags.EXEC_TYPE)).as("no gap once released").isEqualTo('0');

        // $1,200 of $1,150 (104 %): new orders refused.
        setFirmLimit(1_150);
        awaitAction(BreachAction.REJECT_NEW);
        assertThat(text(order(1))).isEqualTo(REFUSED);

        // $1,200 of $1,000 (120 %): the firm's resting orders are cancelled.
        setFirmLimit(1_000);
        awaitAction(BreachAction.CANCEL_ALL);
        for (final String id : resting.subList(2, resting.size())) {
            requireClient().awaitExecReportWithType(id, '4', TIMEOUT);
        }
        assertThat(text(order(1))).isEqualTo(REFUSED);

        // Nothing rests, and the level holds; an operator releases it.
        LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
        assertThat(killSwitchRegistry.logBlocks().view().firmAction(FIRM)).as("a fall alone is no release")
                .isEqualTo(BreachAction.CANCEL_ALL);
        HttpResponse<String> released = send("POST", "/admin/breach-levels/firm/1/firm-open-exposure/release", "");
        assertThat(released.statusCode()).as("the release: %s", released.body()).isEqualTo(200);
        awaitAction(BreachAction.NONE);
        String after = resting.getLast();
        assertThat(order(1).getChar(FixTags.EXEC_TYPE)).as("admitted after the release").isEqualTo('0');
        assertThat(resting.getLast()).isNotEqualTo(after);

        // $50 of $48 (104 %): refused again; a limit raised to $1,000 (5 %) releases it.
        setFirmLimit(48);
        awaitAction(BreachAction.REJECT_NEW);
        assertThat(text(order(1))).isEqualTo(REFUSED);
        setFirmLimit(1_000);
        awaitAction(BreachAction.NONE);
        assertThat(order(1).getChar(FixTags.EXEC_TYPE)).as("admitted after the raised limit").isEqualTo('0');
    }

    // --- helpers ---

    private ArtioFixTestClient requireClient() {
        ArtioFixTestClient started = client;
        if (started == null) {
            throw new IllegalStateException("the client did not start");
        }
        return started;
    }

    /// Sends a buy of `quantity` at 50 and returns its first report; an acknowledged one is resting.
    private FixView order(final int quantity) {
        String id = "BL" + sequence++;
        requireClient().send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity(String.valueOf(quantity)).price("50").build(), id);
        FixView report = requireClient().awaitExecReport(id, TIMEOUT);
        if (report.getChar(FixTags.EXEC_TYPE) == '0') {
            resting.add(id);
        }
        return report;
    }

    private void cancel(final String id) {
        String cancelId = "BC" + sequence++;
        requireClient().send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(id).symbol("AAPL").side('1').build(), cancelId);
        assertThat(requireClient().awaitExecReportWithType(cancelId, '4', TIMEOUT)).isNotNull();
    }

    private static String text(final FixView report) {
        assertThat(report.getChar(FixTags.EXEC_TYPE)).as("refused: %s", report).isEqualTo('8');
        return report.isSetField(FixTags.TEXT) ? report.getString(FixTags.TEXT) : "";
    }

    /// Waits until the session layer applies `action` to the firm (the decider's command is reported back).
    private void awaitAction(final BreachAction action) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (killSwitchRegistry.logBlocks().view().firmAction(FIRM) != action) {
            assertThat(System.nanoTime()).as("firm %d at %s; it is at %s", FIRM, action,
                    killSwitchRegistry.logBlocks().view().firmAction(FIRM)).isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
        }
    }

    /// Sets the firm open-exposure limit at runtime, in dollars, through the admin REST.
    private void setFirmLimit(final long dollars) throws Exception {
        HttpResponse<String> set = send("PUT", "/admin/config/risk.max-firm-open-exposure",
                "{\"value\":" + dollars * DOLLAR + ",\"reason\":\"T-0587 system test\"}");
        assertThat(set.statusCode()).as("the limit of $%d: %s", dollars, set.body()).isBetween(200, 299);
    }

    private HttpResponse<String> send(final String method, final String path, final String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + adminPort + path))
                .header("X-Admin-Key", API_KEY)
                .header("Content-Type", "application/json")
                .timeout(TIMEOUT)
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
    }
}
