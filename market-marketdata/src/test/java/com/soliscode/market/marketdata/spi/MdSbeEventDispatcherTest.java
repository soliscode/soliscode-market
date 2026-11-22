/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for {@link MdSbeEventDispatcher}. Covers:
/// - Fan-out: every registered plugin sees every event.
/// - Rule PLG-6: a plugin that throws does not affect other plugins.
/// - Per-method routing: callback selection matches the dispatched event.
class MdSbeEventDispatcherTest {

    @Test
    @DisplayName("on book changed fans out to all plugins")
    void onBookChangedFansOutToAllPlugins() {
        CountingPlugin a = new CountingPlugin("a", 1);
        CountingPlugin b = new CountingPlugin("b", 1);
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(a, b), List.of());
        MdSbeEventDispatcher dispatcher = new MdSbeEventDispatcher(registry);

        dispatcher.onBookChanged(42, new StubBookChanged(7L, 42));
        dispatcher.onBookChanged(42, new StubBookChanged(8L, 42));

        assertThat(a.bookChangedCount.get()).isEqualTo(2);
        assertThat(b.bookChangedCount.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("on book delta fans out to all plugins")
    void onBookDeltaFansOutToAllPlugins() {
        CountingPlugin a = new CountingPlugin("a", 1);
        CountingPlugin b = new CountingPlugin("b", 1);
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(a, b), List.of());
        MdSbeEventDispatcher dispatcher = new MdSbeEventDispatcher(registry);

        dispatcher.onBookDelta(42, new StubBookDelta(9L, 42));

        assertThat(a.bookDeltaCount.get()).isEqualTo(1);
        assertThat(b.bookDeltaCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("throwing plugin does not affect other plugins per rule PLG6")
    void throwingPluginDoesNotAffectOtherPluginsPerRulePLG6() {
        CountingPlugin good = new CountingPlugin("good", 1);
        ThrowingPlugin bad = new ThrowingPlugin("bad", 1);
        // Order matters: bad first, then good — verifies the loop continues past failure.
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(bad, good), List.of());
        MdSbeEventDispatcher dispatcher = new MdSbeEventDispatcher(registry);

        dispatcher.onBookChanged(42, new StubBookChanged(7L, 42));
        dispatcher.onBookChanged(42, new StubBookChanged(8L, 42));

        assertThat(good.bookChangedCount.get()).isEqualTo(2);
        assertThat(dispatcher.totalErrors()).isEqualTo(2);
    }

    @Test
    @DisplayName("all callback methods route independently")
    void allCallbackMethodsRouteIndependently() {
        CountingPlugin p = new CountingPlugin("p", 1);
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(p), List.of());
        MdSbeEventDispatcher dispatcher = new MdSbeEventDispatcher(registry);

        dispatcher.onBookChanged(42, new StubBookChanged(1L, 42));
        dispatcher.onBookDelta(42, new StubBookDelta(2L, 42));
        dispatcher.onTrade(new MdSbeTrade(42, 1L, 100L, 5L, true, 0L));
        dispatcher.onSecurityState(
                new MdSbeSecurityStateEvent(42, MdSbeSecurityState.HALTED, 0, 0L));
        dispatcher.onSystemEvent(new MdSbeSystemEvent(MdSbeSystemEvent.CODE_MARKET_OPEN, 0L));

        assertThat(p.bookChangedCount.get()).isEqualTo(1);
        assertThat(p.bookDeltaCount.get()).isEqualTo(1);
        assertThat(p.tradeCount.get()).isEqualTo(1);
        assertThat(p.securityStateCount.get()).isEqualTo(1);
        assertThat(p.systemEventCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("primitive on trade builds record with same fields and fans out")
    void primitiveOnTradeBuildsRecordWithSameFieldsAndFansOut() {
        RecordingPlugin a = new RecordingPlugin("a", 1);
        RecordingPlugin b = new RecordingPlugin("b", 1);
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(a, b), List.of());
        MdSbeEventDispatcher dispatcher = new MdSbeEventDispatcher(registry);

        dispatcher.onTrade(/*instrumentId*/ 42, /*tradeId*/ 7L,
                /*price*/ 100_5000L, /*qty*/ 25L,
                /*aggressorIsBuy*/ true, /*executionTimeNanos*/ 1_234_567L);

        assertThat(a.trades).hasSize(1);
        assertThat(b.trades).hasSize(1);
        MdSbeTrade got = a.trades.get(0);
        assertThat(got.instrumentId()).isEqualTo(42);
        assertThat(got.tradeId()).isEqualTo(7L);
        assertThat(got.price()).isEqualTo(100_5000L);
        assertThat(got.quantity()).isEqualTo(25L);
        assertThat(got.aggressorIsBuy()).isTrue();
        assertThat(got.executionTimeNanos()).isEqualTo(1_234_567L);
        assertThat(got.mechanism()).isEqualTo(MdSbeTrade.Mechanism.ORDER_BOOK);
    }

    @Test
    @DisplayName("primitive on rfq trade builds an rfq record and fans out")
    void primitiveOnRfqTradeBuildsAnRfqRecordAndFansOut() {
        // T-0307: an RFQ trade print is a TradeReport with mechanism RFQ.
        RecordingPlugin a = new RecordingPlugin("a", 1);
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(a), List.of());
        MdSbeEventDispatcher dispatcher = new MdSbeEventDispatcher(registry);

        dispatcher.onRfqTrade(42, 9L, 100_5000L, 25L, false, 1_234_567L);

        assertThat(a.trades).containsExactly(new MdSbeTrade(42, 9L, 100_5000L, 25L, false, 1_234_567L,
                MdSbeTrade.Mechanism.RFQ));
    }

    @Test
    @DisplayName("primitive on security state maps trading state and fans out")
    void primitiveOnSecurityStateMapsTradingStateAndFansOut() {
        RecordingPlugin p = new RecordingPlugin("p", 1);
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(p), List.of());
        MdSbeEventDispatcher dispatcher = new MdSbeEventDispatcher(registry);

        dispatcher.onSecurityState(42, TradingState.HALTED, 11, 9_999L);

        assertThat(p.securityStates).hasSize(1);
        MdSbeSecurityStateEvent got = p.securityStates.get(0);
        assertThat(got.instrumentId()).isEqualTo(42);
        assertThat(got.state()).isEqualTo(MdSbeSecurityState.HALTED);
        assertThat(got.reasonCode()).isEqualTo(11);
        assertThat(got.eventTimeNanos()).isEqualTo(9_999L);
    }

    @Test
    @DisplayName("primitive on system event builds record and fans out")
    void primitiveOnSystemEventBuildsRecordAndFansOut() {
        RecordingPlugin p = new RecordingPlugin("p", 1);
        MdSbePluginRegistry registry = new MdSbePluginRegistry(List.of(p), List.of());
        MdSbeEventDispatcher dispatcher = new MdSbeEventDispatcher(registry);

        dispatcher.onSystemEvent(MdSbeSystemEvent.CODE_MARKET_OPEN, 5_555L);

        assertThat(p.systemEvents).hasSize(1);
        MdSbeSystemEvent got = p.systemEvents.get(0);
        assertThat(got.eventCode()).isEqualTo(MdSbeSystemEvent.CODE_MARKET_OPEN);
        assertThat(got.eventTimeNanos()).isEqualTo(5_555L);
    }

    @ParameterizedTest
    @EnumSource(TradingState.class)
    @DisplayName("map trading state is total over all trading states")
    void mapTradingStateIsTotalOverAllTradingStates(final TradingState state) {
        MdSbeSecurityState wire = MdSbeEventDispatcher.mapTradingState(state);
        assertThat(wire).isNotNull();
    }

    @Test
    @DisplayName("map trading state specific mappings")
    void mapTradingStateSpecificMappings() {
        // The auction-cycle path quoted in the F-037 wire AC: matching's
        // CONTINUOUS → PRE_OPEN → OPENING_AUCTION → CONTINUOUS maps to
        // wire-state TRADING → AUCTION_PREOPEN → AUCTION_OPENING → TRADING.
        assertThat(MdSbeEventDispatcher.mapTradingState(TradingState.CONTINUOUS))
                .isEqualTo(MdSbeSecurityState.TRADING);
        assertThat(MdSbeEventDispatcher.mapTradingState(TradingState.PRE_OPEN))
                .isEqualTo(MdSbeSecurityState.AUCTION_PREOPEN);
        assertThat(MdSbeEventDispatcher.mapTradingState(TradingState.OPENING_AUCTION))
                .isEqualTo(MdSbeSecurityState.AUCTION_OPENING);
        // HALTED is the explicit AC-9 case.
        assertThat(MdSbeEventDispatcher.mapTradingState(TradingState.HALTED))
                .isEqualTo(MdSbeSecurityState.HALTED);
        // Aliases described in the dispatcher mapping table.
        assertThat(MdSbeEventDispatcher.mapTradingState(TradingState.POST_CLOSE))
                .isEqualTo(MdSbeSecurityState.TRADING);
        assertThat(MdSbeEventDispatcher.mapTradingState(TradingState.INTRADAY_AUCTION))
                .isEqualTo(MdSbeSecurityState.AUCTION_OPENING);
        assertThat(MdSbeEventDispatcher.mapTradingState(TradingState.PRE_CLOSE))
                .isEqualTo(MdSbeSecurityState.AUCTION_CLOSING);
        assertThat(MdSbeEventDispatcher.mapTradingState(TradingState.CLOSING_AUCTION))
                .isEqualTo(MdSbeSecurityState.AUCTION_CLOSING);
        assertThat(MdSbeEventDispatcher.mapTradingState(TradingState.CLOSED))
                .isEqualTo(MdSbeSecurityState.CLOSED);
        assertThat(MdSbeEventDispatcher.mapTradingState(TradingState.SUSPENDED))
                .isEqualTo(MdSbeSecurityState.SUSPENDED);
    }

    @Test
    @DisplayName("empty registry dispatch is no op")
    void emptyRegistryDispatchIsNoOp() {
        MdSbePluginRegistry registry = new MdSbePluginRegistry();
        MdSbeEventDispatcher dispatcher = new MdSbeEventDispatcher(registry);
        dispatcher.onBookChanged(42, new StubBookChanged(1L, 42));
        // No throws, no failures
        assertThat(dispatcher.totalErrors()).isZero();
    }

    // --- test plugins --------------------------------------------------

    private static class CountingPlugin implements MdSbeFormatPlugin {
        final String fmt;
        final int ver;
        final AtomicInteger bookChangedCount = new AtomicInteger();
        final AtomicInteger bookDeltaCount = new AtomicInteger();
        final AtomicInteger tradeCount = new AtomicInteger();
        final AtomicInteger securityStateCount = new AtomicInteger();
        final AtomicInteger systemEventCount = new AtomicInteger();

        CountingPlugin(final String fmtId, final int verId) {
            this.fmt = fmtId;
            this.ver = verId;
        }

        @Override public String formatId() { return fmt; }
        @Override public int schemaVersion() { return ver; }
        @Override public List<MdSbeChannelBinding> channels() { return List.of(); }
        @Override public MdSbeInstrumentRouter router() { return id -> null; }
        @Override public void start() { /* no-op */ }
        @Override public void stop() { /* no-op */ }
        @Override public void onBookChanged(final BookChanged e) {
            bookChangedCount.incrementAndGet();
        }
        @Override public void onBookDelta(final BookDelta e) {
            bookDeltaCount.incrementAndGet();
        }
        @Override public void onTrade(final MdSbeTrade t) {
            tradeCount.incrementAndGet();
        }
        @Override public void onSecurityState(final MdSbeSecurityStateEvent e) {
            securityStateCount.incrementAndGet();
        }
        @Override public void onSystemEvent(final MdSbeSystemEvent e) {
            systemEventCount.incrementAndGet();
        }
    }

    private static final class ThrowingPlugin extends CountingPlugin {
        ThrowingPlugin(final String fmtId, final int verId) {
            super(fmtId, verId);
        }
        @Override public void onBookChanged(final BookChanged e) {
            throw new RuntimeException("simulated plugin failure");
        }
    }

    /// Captures the actual record fields so tests can assert primitive-param
    /// → record translation in the dispatcher.
    private static class RecordingPlugin implements MdSbeFormatPlugin {
        final String fmt;
        final int ver;
        final List<MdSbeTrade> trades = new ArrayList<>();
        final List<MdSbeSecurityStateEvent> securityStates = new ArrayList<>();
        final List<MdSbeSystemEvent> systemEvents = new ArrayList<>();

        RecordingPlugin(final String fmtId, final int verId) {
            this.fmt = fmtId;
            this.ver = verId;
        }

        @Override public String formatId() { return fmt; }
        @Override public int schemaVersion() { return ver; }
        @Override public List<MdSbeChannelBinding> channels() { return List.of(); }
        @Override public MdSbeInstrumentRouter router() { return id -> null; }
        @Override public void start() { /* no-op */ }
        @Override public void stop() { /* no-op */ }
        @Override public void onBookChanged(final BookChanged e) { /* no-op */ }
        @Override public void onBookDelta(final BookDelta e) { /* no-op */ }
        @Override public void onTrade(final MdSbeTrade t) { trades.add(t); }
        @Override public void onSecurityState(final MdSbeSecurityStateEvent e) {
            securityStates.add(e);
        }
        @Override public void onSystemEvent(final MdSbeSystemEvent e) {
            systemEvents.add(e);
        }
    }

    private record StubBookChanged(long seq, int inst) implements BookChanged {
        @Override public long sequenceNumber() { return seq; }
        @Override public int instrumentId() { return inst; }
        @Override public int bidLevelCount() { return 0; }
        @Override public int askLevelCount() { return 0; }
        @Override public long bidPrice(final int level) { return 0; }
        @Override public long bidQuantity(final int level) { return 0; }
        @Override public long askPrice(final int level) { return 0; }
        @Override public long askQuantity(final int level) { return 0; }
    }

    private record StubBookDelta(long seq, int inst) implements BookDelta {
        @Override public long sequenceNumber() { return seq; }
        @Override public int instrumentId() { return inst; }
        @Override public int entryCount() { return 0; }
        @Override public int side(final int entry) { return 0; }
        @Override public long price(final int entry) { return 0; }
        @Override public long quantity(final int entry) { return 0; }
        @Override public int updateAction(final int entry) { return 0; }
        @Override public int orderCount(final int entry) { return 0; }
    }
}
