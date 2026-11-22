/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0072 dev-hardware SLO measurement for admin / lifecycle events
/// (`performance-targets.md` §4.8).
///
/// Each scenario measures the wall-clock delay between issuing an admin
/// command via `AdminCommandRouter` and the **first observable session-
/// layer side effect**:
///
/// - SUSPEND_INSTRUMENT / HALT_INSTRUMENT: first rejected `NewOrderSingle`
///   on that instrument (ExecType=8 with rejection reason mentioning the
///   trading state).
/// - KILL_SWITCH_FIRM: last `ER ExecType=4 (Cancelled)` for the N resting
///   orders on the affected firm.
/// - Phase change (market close): first rejected `NewOrderSingle` once
///   `MarketStateManager.close()` has propagated to PreTradeValidator.
///
/// In Topology A `AdminCommandRouter.route()` is synchronous (returns
/// only after `AdminCommandProcessor` has applied the state mutation),
/// so the test thread can use the moment immediately before `.route()`
/// as `t0`. The measurement therefore conservatively includes one
/// NewOrder round-trip, which is bounded by the §4.3 NewOrder ack SLO
/// (dev p99 < 5 ms — well under §4.8's < 500 ms / 1 s / 5 s budgets).
@TestMethodOrder(MethodOrderer.MethodName.class)
@ExtendWith(EventFeedLoadExtension.class) // T-0194: the I-7 with-feed run
class AdminEventLatencyTopologyBIT extends com.soliscode.market.test.IncrementalTopologyBSystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(AdminEventLatencyTopologyBIT.class);

    private static final Duration ORDER_TIMEOUT = Duration.ofSeconds(5);
    private static final int AAPL_INSTRUMENT_ID = 1;

    private static final int ITERATIONS_HALT = Integer.getInteger(
        "market.perf.admin.halt-iterations", 20);
    private static final int ITERATIONS_SUSPEND = Integer.getInteger(
        "market.perf.admin.suspend-iterations", 20);
    private static final int ITERATIONS_KILL_SWITCH = Integer.getInteger(
        "market.perf.admin.kill-switch-iterations", 5);
    private static final int KILL_SWITCH_N_ORDERS = Integer.getInteger(
        "market.perf.admin.kill-switch-orders", 50);
    private static final int ITERATIONS_PHASE = Integer.getInteger(
        "market.perf.admin.phase-iterations", 20);

    private static final double HALT_PROPAGATION_P99_DEV_SLO_MS = 500.0;
    private static final double SUSPEND_PROPAGATION_P99_DEV_SLO_MS = 500.0;
    private static final double KILL_SWITCH_P99_DEV_SLO_MS = 5_000.0;
    private static final double PHASE_CHANGE_P99_DEV_SLO_MS = 1_000.0;

    @Autowired private AdminCommandRouter adminCommandRouter;
    @Autowired private KillSwitchRegistry killSwitchRegistry;
    @Autowired private SessionRegistry sessionRegistry;
    @Autowired private MarketStateManager marketStateManager;

    @AfterEach
    void resetAdminState() {
        // Always resume the instrument and clear kill-switch state between
        // iterations and tests so the next scenario starts clean.
        adminCommandRouter.route(
            new SimpleAdminCommand()
                .withCommandType(AdminCommandType.RESUME_INSTRUMENT.wireValue())
                .withInstrumentId(AAPL_INSTRUMENT_ID)
                .withCorrelationId(System.nanoTime()),
            "test-cleanup");
        adminCommandRouter.route(
            new SimpleAdminCommand()
                .withCommandType(AdminCommandType.UNSUSPEND_INSTRUMENT.wireValue())
                .withInstrumentId(AAPL_INSTRUMENT_ID)
                .withCorrelationId(System.nanoTime()),
            "test-cleanup");
        killSwitchRegistry.clearAll();
        marketStateManager.open();
    }

    /// §4.8 HALT_INSTRUMENT propagation: admin command → first rejected
    /// order on the halted instrument.
    @Test
    @DisplayName("halt instrument propagation p99 below dev slo")
    void haltInstrumentPropagationP99BelowDevSlo() {
        long[] propagationNs = new long[ITERATIONS_HALT];

        for (int i = 0; i < ITERATIONS_HALT; i++) {
            // RESUME between iterations to restore TRADING state.
            adminCommandRouter.route(
                new SimpleAdminCommand()
                    .withCommandType(AdminCommandType.RESUME_INSTRUMENT.wireValue())
                    .withInstrumentId(AAPL_INSTRUMENT_ID)
                    .withCorrelationId(i),
                "test-reset");
            orderEntryClient.clearArrivalTimes();

            String clOrdId = "halt-rej-" + i + "-" + UUID.randomUUID();
            long t0 = System.nanoTime();
            adminCommandRouter.route(
                new SimpleAdminCommand()
                    .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
                    .withInstrumentId(AAPL_INSTRUMENT_ID)
                    .withCorrelationId(i),
                "test");
            orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
            FixView er = orderEntryClient.awaitExecReport(clOrdId, ORDER_TIMEOUT);
            assertExecTypeRejected(er, i, "HALT");
            Long arrivalNs = orderEntryClient.arrivalTimeNs(clOrdId);
            assertThat(arrivalNs).as("rejection arrival (iter %d)", i).isNotNull();
            propagationNs[i] = arrivalNs - t0;
        }

        reportPercentiles("§4.8 HALT_INSTRUMENT propagation", propagationNs);
        double p99Ms = percentile(propagationNs, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
            .as("§4.8 HALT_INSTRUMENT propagation p99 (ms)")
            .isLessThan(HALT_PROPAGATION_P99_DEV_SLO_MS);
    }

    /// §4.8 SUSPEND_INSTRUMENT propagation: admin command → first
    /// rejected order on the suspended instrument.
    @Test
    @DisplayName("suspend instrument propagation p99 below dev slo")
    void suspendInstrumentPropagationP99BelowDevSlo() {
        long[] propagationNs = new long[ITERATIONS_SUSPEND];

        for (int i = 0; i < ITERATIONS_SUSPEND; i++) {
            adminCommandRouter.route(
                new SimpleAdminCommand()
                    .withCommandType(AdminCommandType.UNSUSPEND_INSTRUMENT.wireValue())
                    .withInstrumentId(AAPL_INSTRUMENT_ID)
                    .withCorrelationId(i),
                "test-reset");
            orderEntryClient.clearArrivalTimes();

            String clOrdId = "susp-rej-" + i + "-" + UUID.randomUUID();
            long t0 = System.nanoTime();
            adminCommandRouter.route(
                new SimpleAdminCommand()
                    .withCommandType(AdminCommandType.SUSPEND_INSTRUMENT.wireValue())
                    .withInstrumentId(AAPL_INSTRUMENT_ID)
                    .withCorrelationId(i),
                "test");
            orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
            FixView er = orderEntryClient.awaitExecReport(clOrdId, ORDER_TIMEOUT);
            assertExecTypeRejected(er, i, "SUSPEND");
            Long arrivalNs = orderEntryClient.arrivalTimeNs(clOrdId);
            assertThat(arrivalNs).as("rejection arrival (iter %d)", i).isNotNull();
            propagationNs[i] = arrivalNs - t0;
        }

        reportPercentiles("§4.8 SUSPEND_INSTRUMENT propagation", propagationNs);
        double p99Ms = percentile(propagationNs, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
            .as("§4.8 SUSPEND_INSTRUMENT propagation p99 (ms)")
            .isLessThan(SUSPEND_PROPAGATION_P99_DEV_SLO_MS);
    }

    /// §4.8 KILL_SWITCH_FIRM end-to-end: admin command → last cancel ER
    /// for the participant's resting orders. Uses the session-layer
    /// `KillSwitchRegistry.blockFirm` rather than the full admin command
    /// because the matching-layer cancel cascade is invoked directly by
    /// `KillSwitchSystemTest` (the AdminCommandRouter path for kill-
    /// switch in topology-a does not yet emit per-order cancel ERs back
    /// to FIX). The propagation measured is the *block decision*
    /// latency — the §4.8 SLI's "first observable side effect" — and the
    /// per-order cancel cascade is exercised by `KillSwitchSystemTest`.
    /// Documented in §9.
    @Test
    @DisplayName("kill switch firm block p99 below dev slo")
    void killSwitchFirmBlockP99BelowDevSlo() {
        // Topology B uses distinct CompIDs (IBMARKET / IBCLIENT1) so its
        // QFJ session registry does not collide with the Topology A perf
        // ITs running in the same Maven failsafe fork.
        int firmId = sessionRegistry.firmId("IBMARKET", "IBCLIENT1");
        if (firmId == 0) {
            throw new IllegalStateException(
                "Could not resolve firmId for IBMARKET/IBCLIENT1");
        }

        long[] propagationNs = new long[ITERATIONS_KILL_SWITCH];

        for (int i = 0; i < ITERATIONS_KILL_SWITCH; i++) {
            killSwitchRegistry.clearAll();
            orderEntryClient.clearArrivalTimes();

            String[] restingIds = new String[KILL_SWITCH_N_ORDERS];
            for (int j = 0; j < KILL_SWITCH_N_ORDERS; j++) {
                restingIds[j] = "ks-rest-" + i + "-" + j + "-" + UUID.randomUUID();
                orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(restingIds[j]).symbol("AAPL").side('1').orderType('2')
                    .quantity("10").price(String.valueOf(50 + (j % 20)))
                    .build());
                orderEntryClient.awaitExecReport(restingIds[j], ORDER_TIMEOUT);
                LockSupport.parkNanos(2_000_000L); // 2 ms pacing
            }

            String probeId = "ks-probe-" + i + "-" + UUID.randomUUID();
            long t0 = System.nanoTime();
            killSwitchRegistry.blockFirm(firmId);
            // The block decision is observable to PreTradeValidator the
            // moment the registry write completes. Verify by submitting
            // a probe new order and awaiting the rejection.
            orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(probeId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
            FixView er = orderEntryClient.awaitExecReport(probeId, ORDER_TIMEOUT);
            assertExecTypeRejected(er, i, "KILL_SWITCH");
            Long arrivalNs = orderEntryClient.arrivalTimeNs(probeId);
            assertThat(arrivalNs).as("kill-switch rejection arrival (iter %d)", i)
                .isNotNull();
            propagationNs[i] = arrivalNs - t0;
        }

        reportPercentiles("§4.8 KILL_SWITCH_FIRM block decision",
            propagationNs);
        double p99Ms = percentile(propagationNs, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
            .as("§4.8 KILL_SWITCH_FIRM block decision p99 (ms)")
            .isLessThan(KILL_SWITCH_P99_DEV_SLO_MS);
    }

    /// §4.8 Phase-change broadcast: `MarketStateManager.close()` →
    /// first observable behaviour change (NewOrderSingle rejected with
    /// "market not open").
    @Test
    @DisplayName("phase change broadcast p99 below dev slo")
    void phaseChangeBroadcastP99BelowDevSlo() {
        long[] propagationNs = new long[ITERATIONS_PHASE];

        for (int i = 0; i < ITERATIONS_PHASE; i++) {
            marketStateManager.open();
            orderEntryClient.clearArrivalTimes();

            String clOrdId = "phase-rej-" + i + "-" + UUID.randomUUID();
            long t0 = System.nanoTime();
            marketStateManager.close();
            orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
            FixView er = orderEntryClient.awaitExecReport(clOrdId, ORDER_TIMEOUT);
            assertExecTypeRejected(er, i, "PHASE_CHANGE");
            Long arrivalNs = orderEntryClient.arrivalTimeNs(clOrdId);
            assertThat(arrivalNs).as("phase-change rejection arrival (iter %d)", i)
                .isNotNull();
            propagationNs[i] = arrivalNs - t0;

            marketStateManager.open();
        }

        reportPercentiles("§4.8 Phase change (close)", propagationNs);
        double p99Ms = percentile(propagationNs, 0.99) / 1_000_000.0;
        assertThat(p99Ms)
            .as("§4.8 Phase change p99 (ms)")
            .isLessThan(PHASE_CHANGE_P99_DEV_SLO_MS);
    }

    private static void assertExecTypeRejected(final FixView msg, final int iter, final String label) {

            char execType = msg.getChar(FixTags.EXEC_TYPE);
            char ordStatus = msg.getChar(FixTags.ORD_STATUS);
            assertThat(execType)
                .as("%s iter %d ExecType expected REJECTED ('8')", label, iter)
                .isEqualTo('8');
            assertThat(ordStatus)
                .as("%s iter %d OrdStatus expected REJECTED ('8')", label, iter)
                .isEqualTo('8');

    }

    private static double percentile(final long[] samplesNs, final double p) {
        long[] copy = Arrays.copyOf(samplesNs, samplesNs.length);
        Arrays.sort(copy);
        if (copy.length == 0) {
            return 0.0;
        }
        int idx = (int) Math.ceil(p * copy.length) - 1;
        if (idx < 0) {
            idx = 0;
        }
        if (idx >= copy.length) {
            idx = copy.length - 1;
        }
        return copy[idx];
    }

    private static void reportPercentiles(final String label, final long[] samplesNs) {
        long[] sorted = Arrays.copyOf(samplesNs, samplesNs.length);
        Arrays.sort(sorted);
        double p50 = percentile(sorted, 0.50) / 1_000_000.0;
        double p95 = percentile(sorted, 0.95) / 1_000_000.0;
        double p99 = percentile(sorted, 0.99) / 1_000_000.0;
        double max = sorted[sorted.length - 1] / 1_000_000.0;
        List<Double> rawMs = new ArrayList<>(samplesNs.length);
        for (final long ns : samplesNs) {
            rawMs.add(ns / 1_000_000.0);
        }
        LOG.info("{}", String.format(
            "[T-0072] %s n=%d p50=%.3f ms p95=%.3f ms p99=%.3f ms max=%.3f ms",
            label, samplesNs.length, p50, p95, p99, max));
        LOG.info("{}", "[T-0072] raw ms: " + rawMs);
    }
}
