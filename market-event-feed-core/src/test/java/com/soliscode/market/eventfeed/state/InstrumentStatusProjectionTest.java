/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.state;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0190 — the `instrument-status` table follows `PHASE_CHANGE` / `PRICE_REFERENCE`.
class InstrumentStatusProjectionTest {

    private final InMemoryFeedSink sink = new InMemoryFeedSink();
    private final InstrumentStatusProjection projection = new InstrumentStatusProjection(() -> 42L);

    @Test
    @DisplayName("phase changes upsert the instrument row with the rest state columns")
    void phaseChangesUpsertTheInstrumentRowWithTheRestStateColumns() {
        projection.onRecord(phase(1, TradingState.HALTED, AuctionSubPhase.NONE), 5L, sink);
        projection.onRecord(phase(2, TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING), 6L, sink);

        assertThat(row("1")).containsEntry("instrumentId", 1L).containsEntry("tradingState", "HALTED")
                .containsEntry("subPhase", "NONE").containsEntry("halted", true)
                .containsEntry("suspended", false).containsEntry("auction", false)
                .containsEntry("srcSeq", 5L).containsEntry("ts", 42L);
        assertThat(row("2")).containsEntry("tradingState", "INTRADAY_AUCTION")
                .containsEntry("subPhase", "COLLECTING").containsEntry("auction", true)
                .containsEntry("halted", false);

        projection.onRecord(phase(1, TradingState.SUSPENDED, AuctionSubPhase.NONE), 7L, sink);
        projection.onRecord(phase(1, TradingState.CONTINUOUS, AuctionSubPhase.NONE), 8L, sink);
        assertThat(row("1")).containsEntry("tradingState", "CONTINUOUS").containsEntry("halted", false)
                .containsEntry("suspended", false).containsEntry("srcSeq", 8L);
    }

    @Test
    @DisplayName("price reference adds the reference columns to the known row")
    void priceReferenceAddsTheReferenceColumnsToTheKnownRow() {
        projection.onRecord(reference(1, 150_0000L, InstrumentStatusProjection.SOURCE_PHASE_CHANGE), 3L, sink);
        assertThat(sink.rows(InstrumentStatusProjection.ENTITY)).as("no row before a phase is known").isEmpty();

        projection.onRecord(phase(1, TradingState.HALTED, AuctionSubPhase.NONE), 4L, sink);
        assertThat(row("1")).containsEntry("referencePrice", px(150_0000L))
                .containsEntry("referencePriceSource", "LAST_TRADE");

        projection.onRecord(reference(1, 151_0000L, InstrumentStatusProjection.SOURCE_AUCTION_UNCROSS), 5L, sink);
        assertThat(row("1")).containsEntry("referencePrice", px(151_0000L))
                .containsEntry("referencePriceSource", "AUCTION_UNCROSS").containsEntry("tradingState", "HALTED");
    }

    @Test
    @DisplayName("other events and the recovery fence are ignored")
    void otherEventsAndTheRecoveryFenceAreIgnored() {
        projection.onRecord(new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                .orderId(1L).execType(TradingState.HALTED.wireValue()), 1L, sink);
        projection.onRecord(new MutableMatchingEvent().eventType(-1), 2L, sink);
        projection.onRecord(new MutableMatchingEvent().eventType(EventType.PHASE_CHANGE.wireValue())
                .orderId(1L).execType(99), 3L, sink);

        assertThat(sink.rows(InstrumentStatusProjection.ENTITY)).isEmpty();
    }

    @Test
    @DisplayName("source reset clears the table and state")
    void sourceResetClearsTheTableAndState() {
        projection.onRecord(phase(1, TradingState.HALTED, AuctionSubPhase.NONE), 1L, sink);
        projection.onRecord(reference(1, 150_0000L, InstrumentStatusProjection.SOURCE_PHASE_CHANGE), 2L, sink);

        projection.onSourceReset(OpenResult.COLD_START, sink);
        assertThat(sink.rows(InstrumentStatusProjection.ENTITY)).isEmpty();

        projection.onRecord(phase(1, TradingState.CONTINUOUS, AuctionSubPhase.NONE), 1L, sink);
        assertThat(row("1")).doesNotContainKey("referencePrice");
    }

    @Test
    @DisplayName("a price reference after restoring the state updates the known row")
    void aPriceReferenceAfterRestoringTheStateUpdatesTheKnownRow() {
        projection.onRecord(phase(1, TradingState.HALTED, AuctionSubPhase.NONE), 1L, sink);
        InstrumentStatusProjection restored = new InstrumentStatusProjection(() -> 42L);
        restored.restoreState(projection.saveState());

        restored.onRecord(reference(1, 150_0000L, InstrumentStatusProjection.SOURCE_PHASE_CHANGE), 2L, sink);

        assertThat(row("1")).containsEntry("tradingState", "HALTED").containsEntry("referencePrice", px(150_0000L))
                .containsEntry("srcSeq", 2L);
    }

    private Map<String, Object> row(final String key) {
        return sink.row(InstrumentStatusProjection.ENTITY, key).orElseThrow().fields();
    }

    private static MutableMatchingEvent phase(final int instrumentId, final TradingState state,
            final AuctionSubPhase subPhase) {
        return new MutableMatchingEvent().eventType(EventType.PHASE_CHANGE.wireValue()).orderId(instrumentId)
                .execType(state.wireValue()).fillPrice(subPhase.wireValue());
    }

    private static MutableMatchingEvent reference(final int instrumentId, final long price, final int source) {
        return new MutableMatchingEvent().eventType(EventType.PRICE_REFERENCE.wireValue()).orderId(instrumentId)
                .execType(source).fillPrice(price);
    }

    /// A price as the feed writes it: a decimal string (T-0290, row v2).
    private static String px(final long price) {
        return PriceScale.format(price);
    }
}
