package com.soliscode.market.perf;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;

import com.soliscode.market.test.IncrementalTopologyASystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import quickfix.Message;
import quickfix.fix44.NewOrderSingle;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0073 follow-up — focused reproducer for the MD-acceptor subscription
/// lifecycle bug surfaced during the combined `MarketDataLatencyIT` run.
///
/// **Failure mode under investigation:** after a transient `MarketDataTestClient`
/// subscribes to AAPL and then `stop()`s, a *separate* persistent client's
/// subsequent subscription to AAPL stops receiving `35=X` incremental refresh
/// messages even though the matching engine continues to emit `BookChanged`.
/// The hypothesis from the T-0073 §9 caveat was "unsubscribe needs the
/// original `MDReqID`", but a re-read of `MarketDataFIXAcceptor` shows the
/// venue keys subscriptions by `(sessionId, symbol)` — so unsubscribe by
/// symbol should already work. This IT probes where the cleanup actually
/// breaks by exercising the lifecycle in three phases and asserting purely
/// on observable behaviour (35=X delivery) at each step.
///
/// Phases:
///
///   - **A** — Base `marketDataClient` (MDICLIENT1) subscribes AAPL.
///     One book-change order. Assert `35=X` arrives.
///   - **B** — Boot transient `sub2` (MDICLIENT2), subscribe AAPL.
///     One book-change order. Assert `35=X` arrives at both clients.
///   - **C** — Stop transient `sub2` (forces QFJ disconnect → venue
///     `onLogout` should clean up sub2's subscription). One book-change
///     order. Assert `35=X` arrives at `marketDataClient`. **This is the
///     key assertion; the combined-`MarketDataLatencyIT`-run failure
///     suggests this fails.**
class MdLifecycleReproducerIT extends IncrementalTopologyASystemTest {

    private static final Logger log = LoggerFactory.getLogger(MdLifecycleReproducerIT.class);

    private static final Duration AWAIT = Duration.ofSeconds(3);
    private static final Duration QFJ_LOGOUT_SETTLE = Duration.ofMillis(500);

    @Autowired
    private Environment env;

    private int orderClOrdIdCounter;

    @Test
    void lifecycleAcrossTransientSubscriberStop() throws Exception {
        // ---- Phase A: base subscribe, one event, verify delivery ----
        marketDataClient.drainAndClear(Duration.ofMillis(200));
        marketDataClient.subscribeIncremental("AAPL");
        marketDataClient.awaitSnapshot("AAPL", AWAIT);

        submitBookChange();
        Message xPhaseA = marketDataClient.awaitIncremental("AAPL", AWAIT);
        assertThat(xPhaseA).as("Phase A: base client should receive 35=X "
                + "after subscribe + one book-change order").isNotNull();
        log.info("REPRO PhaseA: base received 35=X");

        // ---- Phase B: transient sub2 subscribe, one event, both receive ----
        int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);
        MarketDataTestClient sub2 = new MarketDataTestClient(
                MarketDataTestClient.buildInitiatorSettings(
                        mdPort, "MDICLIENT2", "IMARKET", /*relaxedFieldValidation=*/true),
                "MDICLIENT2", "IMARKET");
        sub2.start();
        try {
            sub2.subscribeIncremental("AAPL");
            sub2.awaitSnapshot("AAPL", AWAIT);

            marketDataClient.clearCaptured();
            sub2.clearCaptured();

            submitBookChange();
            Message xPhaseBSub2 = sub2.awaitIncremental("AAPL", AWAIT);
            Message xPhaseBBase = marketDataClient.awaitIncremental("AAPL", AWAIT);
            assertThat(xPhaseBSub2).as("Phase B: sub2 should receive 35=X")
                    .isNotNull();
            assertThat(xPhaseBBase).as("Phase B: base should still receive 35=X "
                    + "(fan-out to both incremental subscribers)").isNotNull();
            log.info("REPRO PhaseB: both clients received 35=X");
        } finally {
            sub2.stop();
        }

        // ---- Phase C: sub2 stopped — base should still receive 35=X ----
        // Wait for QFJ to process the disconnect and the venue's onLogout
        // to clean up sub2's subscriptions before we submit the next order.
        LockSupport.parkNanos(QFJ_LOGOUT_SETTLE.toNanos());
        marketDataClient.clearCaptured();

        submitBookChange();
        Message xPhaseC = marketDataClient.awaitIncremental("AAPL", AWAIT);
        assertThat(xPhaseC).as("Phase C: after transient sub2 stop()d, base "
                + "client should STILL receive 35=X for new book changes. "
                + "If this assertion fails, the venue's substrate routing "
                + "is leaking state across stopped sessions.").isNotNull();
        log.info("REPRO PhaseC: base received 35=X after sub2 disconnect");

        // Phase D — load-style probe — lives in a separate @Test method
        // (`rptSeqContinuityAcrossSubscribe`) so each scenario can be
        // re-run in isolation.
    }

    /// Phase D — exact failure-mode reproducer for T-0073 combined run.
    /// Models the pattern that the failing scenarios share:
    ///   1. Subscribe + drive load (warmup)
    ///   2. Unsubscribe (or stop) the prior subscription
    ///   3. Re-subscribe (or new client) + drive measurement load
    ///   4. Check whether step 3's 35=X arrivals match step 3's emits
    ///
    /// In the actual T-0073 failure, step 4 yields 0 paired because the
    /// arrival map carries entries from step 1's warmup era (single-key
    /// RptSeq, putIfAbsent, never overwritten), and the measurement-era
    /// arrivals never get recorded for seqs that already exist in the map.
    /// **But that only happens if RptSeq is re-used across subscriptions
    /// (e.g., per-subscription reset).** This test checks that hypothesis.
    @Test
    void rptSeqContinuityAcrossSubscribe() throws Exception {
        // Phase 1: subscribe, drive 50 events, record the LAST RptSeq received.
        marketDataClient.drainAndClear(Duration.ofMillis(200));
        marketDataClient.clearLatencyTaps();
        marketDataClient.subscribeIncremental("AAPL");
        marketDataClient.awaitSnapshot("AAPL", AWAIT);

        for (int i = 0; i < 50; i++) {
            submitBookChange();
            LockSupport.parkNanos(Duration.ofMillis(15).toNanos());
        }
        LockSupport.parkNanos(Duration.ofMillis(300).toNanos());

        long maxRptSeqPhase1 = collectMaxRptSeq("AAPL");
        log.info("REPRO RptSeq Phase1: max RptSeq received={}", maxRptSeqPhase1);
        assertThat(maxRptSeqPhase1).as("Phase 1 should have received some 35=X "
                + "with RptSeq > 0").isGreaterThan(0L);

        // Phase 2: unsubscribe + re-subscribe (same client, fresh MDReqID),
        // drive 50 more events, record the LAST RptSeq received.
        marketDataClient.unsubscribe("AAPL");
        LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
        marketDataClient.drainAndClear(Duration.ofMillis(200));
        marketDataClient.clearLatencyTaps();

        marketDataClient.subscribeIncremental("AAPL");
        marketDataClient.awaitSnapshot("AAPL", AWAIT);

        for (int i = 0; i < 50; i++) {
            submitBookChange();
            LockSupport.parkNanos(Duration.ofMillis(15).toNanos());
        }
        LockSupport.parkNanos(Duration.ofMillis(300).toNanos());

        long minRptSeqPhase2 = collectMinRptSeq("AAPL");
        long maxRptSeqPhase2 = collectMaxRptSeq("AAPL");
        log.info("REPRO RptSeq Phase2: min RptSeq received={}, max={}",
                minRptSeqPhase2, maxRptSeqPhase2);

        // The matching engine's bookSeqNo is per-InstrumentProcessor and
        // monotonic — it does NOT reset on re-subscribe. So Phase 2's
        // RptSeqs should all be > Phase 1's max.
        assertThat(minRptSeqPhase2).as(
                "Phase 2 RptSeq should be > Phase 1 max RptSeq (=%d). "
                + "If Phase 2 starts back at 1, the venue is per-subscription "
                + "re-numbering RptSeq — that's the T-0073 failure mode.",
                maxRptSeqPhase1)
                .isGreaterThan(maxRptSeqPhase1);
    }

    /// Drains all captured 35=X for the symbol and returns the maximum
    /// `RptSeq` seen.
    private long collectMaxRptSeq(final String symbol) {
        long max = 0;
        for (Message m : drainCapturedIncrementals(symbol)) {
            try {
                if (m.isSetField(quickfix.field.RptSeq.FIELD)) {
                    long r = m.getInt(quickfix.field.RptSeq.FIELD);
                    if (r > max) {
                        max = r;
                    }
                }
            } catch (quickfix.FieldNotFound ignored) {
                // skip
            }
        }
        return max;
    }

    private long collectMinRptSeq(final String symbol) {
        long min = Long.MAX_VALUE;
        boolean seen = false;
        for (Message m : drainCapturedIncrementals(symbol)) {
            try {
                if (m.isSetField(quickfix.field.RptSeq.FIELD)) {
                    long r = m.getInt(quickfix.field.RptSeq.FIELD);
                    if (r < min) {
                        min = r;
                    }
                    seen = true;
                }
            } catch (quickfix.FieldNotFound ignored) {
                // skip
            }
        }
        return seen ? min : 0;
    }

    private java.util.List<Message> drainCapturedIncrementals(final String symbol) {
        java.util.List<Message> out = new java.util.ArrayList<>();
        while (true) {
            try {
                Message m = marketDataClient.awaitIncremental(symbol,
                        Duration.ofMillis(50));
                out.add(m);
            } catch (AssertionError noMore) {
                return out;
            }
        }
    }

    /// T-0073 combined-run diagnostic — mirrors the failure shape of
    /// `aaMultiInstrument` → `abSubscriberCount` running back-to-back.
    /// Logs arrival counts at each phase so the missing-samples pattern
    /// is visible in the test output.
    @Test
    void combinedSequence_diagnostic() throws Exception {
        int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

        // ---- Phase 1: simulate aaMultiInstrument ----
        MarketDataTestClient n2 = new MarketDataTestClient(
                MarketDataTestClient.buildInitiatorSettings(
                        mdPort, "MDICLIENT2", "IMARKET", /*relaxedFieldValidation=*/true),
                "MDICLIENT2", "IMARKET");
        n2.start();
        try {
            n2.subscribeIncremental("AAPL");
            n2.subscribeIncremental("MSFT");
            n2.awaitSnapshot("AAPL", AWAIT);
            n2.awaitSnapshot("MSFT", AWAIT);

            // Warmup-like load: 200 orders to AAPL
            for (int i = 0; i < 200; i++) {
                submitBookChange();
                LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
            }
            LockSupport.parkNanos(Duration.ofMillis(300).toNanos());
            int n2Aapl = n2.capturedIncrementalCount("AAPL");
            int n2Msft = n2.capturedIncrementalCount("MSFT");
            log.info("DIAG Phase1 (n2 sub MDICLIENT2): AAPL count={} MSFT count={}",
                    n2Aapl, n2Msft);
        } finally {
            n2.stop();
        }

        // QFJ disconnect settle.
        LockSupport.parkNanos(Duration.ofMillis(800).toNanos());

        // ---- Phase 2: simulate abSubscriberCount (reuses MDICLIENT2) ----
        MarketDataTestClient sub1 = new MarketDataTestClient(
                MarketDataTestClient.buildInitiatorSettings(
                        mdPort, "MDICLIENT2", "IMARKET", /*relaxedFieldValidation=*/true),
                "MDICLIENT2", "IMARKET");
        MarketDataTestClient sub2 = new MarketDataTestClient(
                MarketDataTestClient.buildInitiatorSettings(
                        mdPort, "MDICLIENT3", "IMARKET", /*relaxedFieldValidation=*/true),
                "MDICLIENT3", "IMARKET");
        MarketDataTestClient sub3 = new MarketDataTestClient(
                MarketDataTestClient.buildInitiatorSettings(
                        mdPort, "MDICLIENT4", "IMARKET", /*relaxedFieldValidation=*/true),
                "MDICLIENT4", "IMARKET");
        sub1.start();
        sub2.start();
        sub3.start();
        try {
            sub1.subscribeIncremental("AAPL");
            sub2.subscribeIncremental("AAPL");
            sub3.subscribeIncremental("AAPL");
            sub1.awaitSnapshot("AAPL", AWAIT);
            sub2.awaitSnapshot("AAPL", AWAIT);
            sub3.awaitSnapshot("AAPL", AWAIT);

            for (int i = 0; i < 200; i++) {
                submitBookChange();
                LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
            }
            LockSupport.parkNanos(Duration.ofMillis(300).toNanos());

            int s1 = sub1.capturedIncrementalCount("AAPL");
            int s2 = sub2.capturedIncrementalCount("AAPL");
            int s3 = sub3.capturedIncrementalCount("AAPL");
            log.info("DIAG Phase2 sub1(MDICLIENT2) AAPL count={}", s1);
            log.info("DIAG Phase2 sub2(MDICLIENT3) AAPL count={}", s2);
            log.info("DIAG Phase2 sub3(MDICLIENT4) AAPL count={}", s3);
        } finally {
            sub1.stop();
            sub2.stop();
            sub3.stop();
        }
    }

    private void submitBookChange() throws Exception {
        String clOrdId = "REPRO-" + (++orderClOrdIdCounter);
        char side = (orderClOrdIdCounter % 2 == 0) ? '1' : '2';
        BigDecimal price = (orderClOrdIdCounter % 2 == 0)
                ? new BigDecimal("90.00")
                : new BigDecimal("110.00");
        NewOrderSingle nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side(side)
                .orderType('2').quantity(new BigDecimal("1"))
                .price(price)
                .build();
        orderEntryClient.send(nos);
        orderEntryClient.awaitExecReport(clOrdId, AWAIT);
    }
}
