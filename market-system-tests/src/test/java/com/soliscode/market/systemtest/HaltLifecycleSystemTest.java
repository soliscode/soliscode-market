/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0035 — end-to-end lifecycle for per-instrument halt signalling:
/// subscribe → halt instrument → assert `35=f` broadcast received →
/// submit order → assert `35=8` rejection → resume → assert `35=f`
/// broadcast received → submit order → fills cleanly. Drives the full
/// stack via the FIX wire, using `SessionTradingStateCache.setState` as
/// the halt trigger (mirrors the `TradingScheduler` / admin command
/// write path).
///
/// Sister test to [TradingStateSystemTest], which covers the
/// PreTradeValidator reject vocabulary; this test focuses on the
/// `35=f` broadcast contract added in T-0035.
///
/// T-0131 wave-3 migration — `35=f` broadcasts are captured on the
/// Artio client; the helper scans `capturedMessages()` for the matching
/// Symbol + SecurityTradingStatus tuple.
class HaltLifecycleSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int INSTRUMENT_AAPL = 1;

    @Autowired
    private SessionTradingStateCache sessionTradingStateCache;

    @BeforeEach
    void ensureContinuous() {
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CONTINUOUS);
        artioOrderEntryClient.clearCaptured();
    }

    @AfterEach
    void restoreContinuous() {
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CONTINUOUS);
    }

    /// T-0219 (finding 7): a cancel/replace sent while the instrument is halted is rejected
    /// with an OrderCancelReject, and leaves the order exactly as it was: after the resume it
    /// is cancelled by its original ClOrdID.
    @Test
    @DisplayName("replace while halted is rejected and the order is unchanged")
    void replaceWhileHaltedIsRejectedAndTheOrderIsUnchanged() {
        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("88").build(), orderId);
        FixView ack = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.HALTED);
        String replaceId = uniqueId();
        artioOrderEntryClient.send(
                com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder.create()
                        .origClOrdId(orderId).clOrdId(replaceId).symbol("AAPL").side('1').orderType('2')
                        .quantity(new java.math.BigDecimal("50")).price(new java.math.BigDecimal("87"))
                        .build(), replaceId);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);
        assertThat(reject.getChar(434)).as("response to a cancel/replace").isEqualTo('2');
        assertThat(reject.getString(37)).isEqualTo(ack.getString(37));
        assertThat(reject.getChar(39)).as("still open").isEqualTo('0');
        assertThat(reject.getString(41)).isEqualTo(orderId);

        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CONTINUOUS);
        String cancelId = uniqueId();
        artioOrderEntryClient.send(
                com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder.create()
                        .origClOrdId(orderId).clOrdId(cancelId).symbol("AAPL").side('1').build(), cancelId);
        FixView cancelled = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(cancelled.getChar(FixTags.EXEC_TYPE)).isEqualTo('4');
        assertThat(cancelled.getString(41)).as("the order's own ClOrdID").isEqualTo(orderId);
    }

    /// T-0219 (finding 7): the same for a suspended instrument.
    @Test
    @DisplayName("replace while suspended is rejected")
    void replaceWhileSuspendedIsRejected() {
        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("86").build(), orderId);
        FixView ack = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.SUSPENDED);
        String replaceId = uniqueId();
        artioOrderEntryClient.send(
                com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder.create()
                        .origClOrdId(orderId).clOrdId(replaceId).symbol("AAPL").side('1').orderType('2')
                        .quantity(new java.math.BigDecimal("50")).price(new java.math.BigDecimal("85"))
                        .build(), replaceId);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);
        assertThat(reject.getChar(434)).isEqualTo('2');
        assertThat(reject.getString(37)).isEqualTo(ack.getString(37));
        assertThat(reject.getString(41)).isEqualTo(orderId);
    }

    @Test
    @DisplayName("halt lifecycle broadcasts security status rejects orders then resumes")
    void haltLifecycleBroadcastsSecurityStatusRejectsOrdersThenResumes() {
        // 1. Halt AAPL — broadcaster fires 35=f with 326=2 (TradingHalt).
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.HALTED);

        FixView haltStatus = awaitSecurityStatus("AAPL", 2, TIMEOUT);
        assertThat(haltStatus.getString(FixTags.SYMBOL))
                .as("35=f Symbol (55) for halt broadcast")
                .isEqualTo("AAPL");

        // 2. New order during halt is rejected (ExecType=8).
        String haltedOrder = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(haltedOrder).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build(), haltedOrder);
        FixView rejected = artioOrderEntryClient.awaitExecReport(haltedOrder, TIMEOUT);
        assertThat(rejected.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (150) during halt")
                .isEqualTo('8');

        // 3. Resume to CONTINUOUS — broadcaster fires 35=f with 326=17 (ReadyToTrade).
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CONTINUOUS);
        awaitSecurityStatus("AAPL", 17, TIMEOUT);

        // 4. New order after resume is accepted (ExecType=0).
        artioOrderEntryClient.clearCaptured();
        String resumedOrder = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(resumedOrder).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build(), resumedOrder);
        FixView ack = artioOrderEntryClient.awaitExecReport(resumedOrder, TIMEOUT);
        assertThat(ack.getChar(FixTags.EXEC_TYPE))
                .as("ExecType (150) after resume")
                .isEqualTo('0');
    }

    @Test
    @DisplayName("halt lifecycle emits full fix 326 vocabulary")
    void haltLifecycleEmitsFullFix326Vocabulary() {
        // Lock in two of the multi-digit 326 codes T-0035's SPI widening unlocked. T-0291: closed is
        // 18 (Not available for trading) and pre-open 21 (Pre-open); they were 2 and 20.
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CLOSED);
        awaitSecurityStatus("AAPL", 18, TIMEOUT);

        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.PRE_OPEN);
        awaitSecurityStatus("AAPL", 21, TIMEOUT);
    }

    // ----- helpers -----

    /// Waits for a `35=f` carrying the given Symbol + SecurityTradingStatus.
    /// Tolerant of stray broadcasts from setUp/AfterEach or scheduler ticks.
    private FixView awaitSecurityStatus(final String symbol, final int status,
                                         final Duration timeout) {
        final long deadline = System.nanoTime() + timeout.toNanos();
        int lastChecked = 0;
        while (System.nanoTime() < deadline) {
            List<FixView> snapshot = artioOrderEntryClient.capturedMessages();
            for (int i = lastChecked; i < snapshot.size(); i++) {
                FixView m = snapshot.get(i);
                if (!"f".equals(m.msgType())) {
                    continue;
                }
                if (m.isSetField(FixTags.SYMBOL)
                        && symbol.equals(m.getString(FixTags.SYMBOL))
                        && m.isSetField(FixTags.SECURITY_TRADING_STATUS)
                        && m.getInt(FixTags.SECURITY_TRADING_STATUS) == status) {
                    return m;
                }
            }
            lastChecked = snapshot.size();
            LockSupport.parkNanos(50_000_000L);
        }
        throw new AssertionError("No 35=f with symbol=" + symbol
                + " 326=" + status + " within " + timeout);
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
