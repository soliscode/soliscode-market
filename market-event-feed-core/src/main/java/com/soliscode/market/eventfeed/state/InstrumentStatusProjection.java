/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.state;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.Projection;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.eventfeed.StatefulProjection;
import com.soliscode.market.eventfeed.source.OpenResult;

/// The `instrument-status` state table (ADR-037 §3, T-0190), keyed by instrumentId, from the event
/// log:
///
/// - `PHASE_CHANGE` — the instrument's trading phase and auction sub-phase, emitted by the matching
///   layer for every scheduled and admin (halt / resume / suspend / unsuspend / auction trigger)
///   transition, in the order they happen, and for every instrument's current state when matching
///   starts (T-0206), so each instrument has a row from venue start;
/// - `PRICE_REFERENCE` — the instrument's reference price: the last trade price reported with each
///   phase change, or an auction's execution price.
///
/// Columns: `instrumentId`, `tradingState`, `subPhase`, `halted`, `suspended`, `auction` (the same as
/// `GET /admin/instruments/{symbol}/state`), plus `referencePrice` / `referencePriceSource` once a
/// reference exists. A reset of the event-log source clears the table; the replay rebuilds it.
///
/// Thread safety: feed thread only.
public final class InstrumentStatusProjection implements Projection<MatchingEvent>, StatefulProjection {

    /// Entity name.
    public static final String ENTITY = "instrument-status";

    /// `PRICE_REFERENCE` source code: the last trade price, with a phase change.
    public static final int SOURCE_PHASE_CHANGE = 1;
    /// `PRICE_REFERENCE` source code: an auction's execution price.
    public static final int SOURCE_AUCTION_UNCROSS = 2;

    /// T-0290 (ADR 046): 2, the reference price as a decimal string.
    private static final int ROW_VERSION = 2;

    private final LongSupplier clock;
    private final Map<Integer, Status> statuses = new HashMap<>();

    /// Creates the projection.
    ///
    /// @param clockArg epoch-millis clock for the rows' timestamp (event-log times are not epoch)
    public InstrumentStatusProjection(final LongSupplier clockArg) {
        this.clock = clockArg;
    }

    @Override
    public void onRecord(final MatchingEvent event, final long srcSeq, final FeedSink sink) {
        int type = event.eventType();
        if (type == EventType.PHASE_CHANGE.wireValue()) {
            TradingState state = TradingState.fromWireValue(event.execType());
            AuctionSubPhase subPhase = AuctionSubPhase.fromWireValue((int) event.fillPrice());
            if (state == null || subPhase == null) {
                return;
            }
            Status status = status(event);
            status.state = state;
            status.subPhase = subPhase;
            emit(status, srcSeq, sink);
        } else if (type == EventType.PRICE_REFERENCE.wireValue()) {
            Status status = status(event);
            status.referencePrice = event.fillPrice();
            status.referenceSource = event.execType();
            if (status.state != null) {
                emit(status, srcSeq, sink);
            }
        }
    }

    @Override
    public void onSourceReset(final OpenResult reason, final FeedSink sink) {
        statuses.clear();
        sink.clear(ENTITY);
    }

    @Override
    public String stateKey() {
        return ENTITY;
    }

    /// T-0197: each instrument's known phase and reference price.
    @Override
    public byte[] saveState() {
        StateCodec out = StateCodec.writer().putInt(statuses.size());
        statuses.forEach((instrumentId, status) -> {
            TradingState state = status.state;
            out.putInt(instrumentId).putInt(state == null ? -1 : state.wireValue())
                    .putInt(status.subPhase.wireValue()).putLong(status.referencePrice).putInt(status.referenceSource);
        });
        return out.toByteArray();
    }

    @Override
    public void restoreState(final byte[] saved) {
        StateCodec in = StateCodec.reader(saved);
        statuses.clear();
        int count = in.getInt();
        for (int i = 0; i < count; i++) {
            Status status = new Status(in.getInt());
            int state = in.getInt();
            status.state = state < 0 ? null : TradingState.fromWireValue(state);
            AuctionSubPhase subPhase = AuctionSubPhase.fromWireValue(in.getInt());
            status.subPhase = subPhase == null ? AuctionSubPhase.NONE : subPhase;
            status.referencePrice = in.getLong();
            status.referenceSource = in.getInt();
            statuses.put(status.instrumentId, status);
        }
    }

    private Status status(final MatchingEvent event) {
        int instrumentId = (int) (event.orderId() & 0xFFFF_FFFFL);
        return statuses.computeIfAbsent(instrumentId, Status::new);
    }

    private void emit(final Status status, final long srcSeq, final FeedSink sink) {
        TradingState state = status.state;
        if (state == null) {
            return;
        }
        FeedRow.Builder row = FeedRow.builder(ROW_VERSION, srcSeq, clock.getAsLong())
                .int64("instrumentId", status.instrumentId)
                .string("tradingState", state.name())
                .string("subPhase", status.subPhase.name())
                .bool("halted", state == TradingState.HALTED)
                .bool("suspended", state == TradingState.SUSPENDED)
                .bool("auction", state == TradingState.OPENING_AUCTION
                        || state == TradingState.INTRADAY_AUCTION
                        || state == TradingState.CLOSING_AUCTION);
        if (status.referencePrice > 0L) {
            row.string("referencePrice", PriceScale.format(status.referencePrice))
                    .string("referencePriceSource", status.referenceSource == SOURCE_AUCTION_UNCROSS
                            ? "AUCTION_UNCROSS" : "LAST_TRADE");
        }
        sink.upsert(ENTITY, Integer.toString(status.instrumentId), row.build());
    }

    /// The last known status of one instrument.
    private static final class Status {
        private final int instrumentId;
        private @Nullable TradingState state;
        private AuctionSubPhase subPhase = AuctionSubPhase.NONE;
        private long referencePrice;
        private int referenceSource;

        Status(final int instrumentIdArg) {
            this.instrumentId = instrumentIdArg;
        }
    }
}
