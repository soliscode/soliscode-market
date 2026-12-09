/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.market;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.function.LongSupplier;

import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.collections.IntArrayList;
import org.agrona.collections.Long2LongHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Side;
import com.soliscode.market.eventfeed.EventId;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.Projection;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.eventfeed.StatefulProjection;
import com.soliscode.market.eventfeed.source.CommandLogRecord;
import com.soliscode.market.eventfeed.source.OpenResult;

/// The `trade-stats` state table (ADR-037 §3, T-0191), keyed by instrumentId: last price and quantity,
/// volume, VWAP and trade count, **conflated** like `book`.
///
/// Event-log execution reports carry neither the instrument nor the side, so the projection joins
/// them to the command log on `orderId`: [#commandLog] maps each `NEW_ORDER` to its instrument and
/// side, retired when the order's last report arrives (filled, cancelled, rejected or expired). The
/// two logs are read independently, so a fill read before its order's command waits in a bounded
/// pending buffer until the command is read.
///
/// **Trades.** Every trade produces one fill report per side, both carrying the trade's `fillId`; the
/// first one counts. (Auction fills have `fillId` 0 and are counted on their buy side.)
/// **Busts** (`ExecType` 7) subtract the busted fill; if it was the last trade, "last" falls back to
/// the instrument's previous unbusted fill. **Corrections** (`ExecType` 8, carrying the original
/// `fillId` and the corrected price and quantity) replace the original fill's contribution; the
/// corrected fill is then known as `fillId ^ Long.MIN_VALUE`, the id a later bust uses. Both need the
/// original fill, so recent fills are kept in a bounded ring (`fillHistoryCapacity`); a bust or
/// correction of a fill older than that is logged and skipped.
///
/// The statistics cover every trade from the start of the logs the feed has read; they are not
/// reset daily. (Since T-0247 the event log carries an `EOD_CUT` marker at each end of day, which a
/// daily reset could use.)
///
/// Columns: `instrumentId`, `tradeCount`, `volume`, `vwap` and `lastPx` (decimal strings, T-0290;
/// `vwap` is 0 without trades), `lastQty`.
///
/// **Trade records (T-0192).** The same join also feeds the `trades` event stream: one record per
/// execution report — each side of every fill, and every bust and correction report — keyed by
/// instrumentId and carrying the report's `eventSeqNo` — its event-log queue index, which
/// `EventLogWriter` returns as the event sequence number (the stored `eventSeqNo` field is not
/// populated) — the stable deduplication key (a record is re-emitted after a restart from the
/// checkpoint, never lost). A bust or correction report comes
/// after its order has left the join (filled), so its instrument and side come from the fill
/// history; one of a fill older than the history is still recorded, with instrument and side 0.
///
/// **RFQ trades (T-0307, ADR 049 §7).** [#rfqEvents] reads RFQ's events (T-0617, ADR 067 section 8: RFQ's
/// recorded output): each `TRADE_EXECUTED` leg is a `trades` record (`mechanism` `RFQ`, keyed by instrumentId,
/// its `eventId` the output record's identity, from [#rfqEventIds]; `srcSeq` its record number), and each RFQ
/// trade counts once in the statistics: its first leg read (the requester's; the two legs are journaled one after
/// the other with the same trade id). The last trade counted is kept with the checkpointed state, so
/// a feed resumed between the two legs does not count the second as a new trade. Order-book records
/// carry `mechanism` `ORDER_BOOK`; every record is version 3. `srcSeq` is per source (ADR 037
/// rule 4 as amended): a consumer orders and deduplicates within one mechanism.
///
/// **Per mechanism.** The feed resets and replays one source at a time, so each instrument's figures
/// are kept per mechanism (count, volume, notional, last price and quantity with the trade's time)
/// and checkpointed apart: a reset of the event log clears only the order-book part, one of RFQ's
/// source only the RFQ part. The row combines them: counts, volumes and notionals summed (VWAP from
/// the sums), "last" the later of the two by trade time — an order-book fill's execution time
/// (`executionTimestampNs`; when the event carries none, the feed clock when the fill was read), an
/// RFQ trade's `transactTimeMs` (likewise the feed clock for an entry without one); on a tie the
/// order book's. A row's `srcSeq` is that of the last record, of either source, that changed it. A
/// state checkpointed before T-0307 (one part) is restored as the order-book part.
///
/// Memory: one slot per instrument, a join map bounded by the live orders, a pending buffer and a
/// fill ring of fixed capacity — none grows with the event rate.
///
/// Thread safety: feed thread only.
public final class TradeStatsProjection implements StatefulProjection {

    /// Entity name.
    public static final String ENTITY = "trade-stats";

    /// Event stream of trade records (T-0192).
    public static final String TRADES = "trades";

    private static final Logger LOG = LoggerFactory.getLogger(TradeStatsProjection.class);
    /// T-0290 (ADR 046): 2, the prices as decimal strings.
    private static final int ROW_VERSION = 2;
    /// T-0290 (ADR 046): 2, `px` as a decimal string. T-0307 (ADR 049 §7): 3, `mechanism` and the RFQ
    /// records. T-0524 (ADR 063, section 4): 4, `eventId` and its parts in place of `eventSeqNo` and
    /// `rfqEventSeqNo`.
    private static final int TRADE_VERSION = 4;
    /// T-0307: the first int of a saved state; a state saved before starts with its order count (>= 0).
    private static final int STATE_FORMAT_PER_MECHANISM = -2;
    /// T-0524: as [#STATE_FORMAT_PER_MECHANISM], with each waiting report's identity.
    private static final int STATE_FORMAT_WITH_IDS = -3;
    private static final String ORDER_BOOK = "ORDER_BOOK";
    private static final String RFQ = "RFQ";
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long MISSING = -1L;
    private static final int RECENT_FILLS = 16;
    private static final int MAX_PENDING = 100_000;
    private static final long NEVER_EMITTED = Long.MIN_VALUE / 2;

    private final Codec<MatchingCommand, MatchingEvent> codec;
    private final long intervalMillis;
    private final LongSupplier clock;

    /// orderId → (instrumentId << 8 | side).
    private final Long2LongHashMap orders = new Long2LongHashMap(MISSING);
    /// Fills read before their order's command, in arrival order.
    private final ArrayDeque<Report> pending = new ArrayDeque<>();

    // Fill ring: slot → fill; fillId → slot.
    private final long[] ringFillId;
    private final int[] ringInstrument;
    private final long[] ringPx;
    private final long[] ringQty;
    /// The fill's trade time, epoch millis.
    private final long[] ringTimeMs;
    private final boolean[] ringBusted;
    /// The buy and sell orders of each remembered fill, for the side of its bust / correction reports.
    private final long[] ringBuyOrder;
    private final long[] ringSellOrder;
    private final Long2LongHashMap fillSlots = new Long2LongHashMap(MISSING);
    private int ringNext;

    private final Int2ObjectHashMap<Stats> stats = new Int2ObjectHashMap<>();
    private final IntArrayList dirty = new IntArrayList();

    /// The RFQ trade counted last (its trade, RFQ and quote ids), so its other leg is not counted.
    private long lastRfqTradeId = MISSING;
    private long lastRfqId = MISSING;
    private long lastRfqQuoteId = MISSING;
    /// T-0524: the identity of the record being projected, from its source.
    private EventId.Current eventIds = EventId.Current.QUEUE;
    private EventId.Current rfqEventIds = EventId.Current.NONE;

    /// Creates the projection.
    ///
    /// @param codecArg the venue's matching-command codec, to decode command-log payloads
    /// @param intervalMillisArg minimum time between two rows of one instrument (default 250 ms)
    /// @param fillHistoryCapacity how many recent fills are kept for busts and corrections
    /// @param clockArg epoch-millis clock
    public TradeStatsProjection(final Codec<MatchingCommand, MatchingEvent> codecArg, final long intervalMillisArg,
            final int fillHistoryCapacity, final LongSupplier clockArg) {
        if (fillHistoryCapacity < 1) {
            throw new IllegalArgumentException("fillHistoryCapacity must be >= 1: " + fillHistoryCapacity);
        }
        this.codec = codecArg;
        this.intervalMillis = Math.max(0L, intervalMillisArg);
        this.clock = clockArg;
        this.ringFillId = new long[fillHistoryCapacity];
        this.ringInstrument = new int[fillHistoryCapacity];
        this.ringPx = new long[fillHistoryCapacity];
        this.ringQty = new long[fillHistoryCapacity];
        this.ringTimeMs = new long[fillHistoryCapacity];
        this.ringBusted = new boolean[fillHistoryCapacity];
        this.ringBuyOrder = new long[fillHistoryCapacity];
        this.ringSellOrder = new long[fillHistoryCapacity];
    }

    /// T-0524 (ADR 063, section 4): where the identity of each event-log record comes from: a matching cluster's
    /// output source says which record it is delivering; off a cluster, a record is its queue index.
    ///
    /// @param ids the source's identities
    /// @return this projection
    public TradeStatsProjection eventIds(final EventId.Current ids) {
        this.eventIds = ids;
        return this;
    }

    /// T-0617 (ADR 067, section 8): where the identity of each RFQ record comes from: RFQ's output source says
    /// which record it is delivering.
    ///
    /// @param ids the RFQ source's identities
    /// @return this projection
    public TradeStatsProjection rfqEventIds(final EventId.Current ids) {
        this.rfqEventIds = ids;
        return this;
    }

    /// T-0524 (ADR 063, section 4): the half over a matching cluster's output: each fill carries its instrument and
    /// side (T-0271), so the order join is made from the fill itself, and no command log is read.
    ///
    /// @return a projection over the output's events
    public Projection<MatchingEvent> outputLog() {
        Projection<MatchingEvent> events = eventLog();
        return new Projection<>() {
            @Override
            public void onRecord(final MatchingEvent event, final long srcSeq, final FeedSink sink) {
                int execType = event.execType();
                boolean fill = execType == ExecType.FILL.wireValue() || execType == ExecType.PARTIAL_FILL.wireValue();
                if (event.eventType() == EventType.EXEC_REPORT.wireValue() && !event.isRequestRefusal() && fill) {
                    // Fills only: busts and corrections take theirs from the fill history (Codex's review of T-0524)
                    orders.put(event.orderId(), ((long) event.instrumentId() << 8) | (event.side() & 0xFF));
                }
                events.onRecord(event, srcSeq, sink);
            }

            @Override
            public void onTick(final long nowMillis, final FeedSink sink) {
                events.onTick(nowMillis, sink);
            }

            @Override
            public void onSourceReset(final OpenResult reason, final FeedSink sink) {
                orders.clear();
                events.onSourceReset(reason, sink);
            }
        };
    }

    /// Returns the command-log half: the orderId → instrument / side join.
    ///
    /// @return a projection over command-log records
    public Projection<CommandLogRecord> commandLog() {
        return new Projection<>() {
            @Override
            public void onRecord(final CommandLogRecord record, final long srcSeq, final FeedSink sink) {
                onCommand(record, sink);
            }

            @Override
            public void onSourceReset(final OpenResult reason, final FeedSink sink) {
                orders.clear(); // the command log replays from its start and rebuilds the join
            }
        };
    }

    /// Returns the event-log half: fills, busts and corrections, and the conflated rows.
    ///
    /// @return a projection over event-log records
    public Projection<MatchingEvent> eventLog() {
        return new Projection<>() {
            @Override
            public void onRecord(final MatchingEvent event, final long srcSeq, final FeedSink sink) {
                // T-0219: a refused cancel or cancel/replace reports nothing about the order.
                if (event.eventType() == EventType.EXEC_REPORT.wireValue() && !event.isRequestRefusal()) {
                    long executionNs = event.executionTimestampNs();
                    long timeMs = executionNs > 0 ? executionNs / NANOS_PER_MILLI : clock.getAsLong();
                    onReport(new Report(event.orderId(), event.execType(), event.fillPrice(), event.fillQuantity(),
                            event.leavesQuantity(), event.fillId(), srcSeq, timeMs, eventIds.of(srcSeq)), sink);
                }
            }

            @Override
            public void onTick(final long nowMillis, final FeedSink sink) {
                flush(nowMillis, sink);
            }

            @Override
            public void onSourceReset(final OpenResult reason, final FeedSink sink) {
                pending.clear();
                fillSlots.clear();
                ringNext = 0;
                resetPart(true, sink);
            }
        };
    }

    /// T-0307: returns the RFQ half: each `TRADE_EXECUTED` leg of RFQ's output (T-0617).
    ///
    /// @return a projection over RFQ events
    public Projection<RfqEvent> rfqEvents() {
        return new Projection<>() {
            @Override
            public void onRecord(final RfqEvent event, final long srcSeq, final FeedSink sink) {
                if (event.eventType() == RfqEvent.TRADE_EXECUTED) {
                    onRfqLeg(event, srcSeq, sink);
                }
            }

            @Override
            public void onTick(final long nowMillis, final FeedSink sink) {
                flush(nowMillis, sink);
            }

            @Override
            public void onSourceReset(final OpenResult reason, final FeedSink sink) {
                lastRfqTradeId = MISSING;
                lastRfqId = MISSING;
                lastRfqQuoteId = MISSING;
                resetPart(false, sink);
            }
        };
    }

    @Override
    public String stateKey() {
        return ENTITY;
    }

    /// T-0197: everything — the order join, parked fills, the fill history, each instrument's
    /// statistics per mechanism and the RFQ trade counted last — so a resumed feed counts exactly as an
    /// uninterrupted one.
    @Override
    public byte[] saveState() {
        StateCodec out = StateCodec.writer();
        out.putInt(STATE_FORMAT_WITH_IDS);
        out.putInt(orders.size());
        orders.forEach((orderId, packed) -> out.putLong(orderId).putLong(packed));
        out.putInt(pending.size());
        for (final Report event : pending) {
            out.putLong(event.orderId()).putInt(event.execType()).putLong(event.price()).putLong(event.qty())
                    .putLong(event.leaves()).putLong(event.fillId()).putLong(event.srcSeq())
                    .putLong(event.timeMs());
            EventId id = event.id();
            out.putString(id.text()).putLong(id.incarnation()).putInt(id.shard()).putLong(id.commandNumber())
                    .putInt(id.count());
        }
        out.putInt(ringFillId.length).putInt(ringNext);
        for (int i = 0; i < ringFillId.length; i++) {
            out.putLong(ringFillId[i]).putInt(ringInstrument[i]).putLong(ringPx[i]).putLong(ringQty[i])
                    .putBoolean(ringBusted[i]).putLong(ringBuyOrder[i]).putLong(ringSellOrder[i])
                    .putLong(ringTimeMs[i]);
        }
        out.putInt(fillSlots.size());
        fillSlots.forEach((fillId, slot) -> out.putLong(fillId).putLong(slot));
        out.putInt(stats.size());
        stats.forEach((instrumentId, st) -> {
            out.putInt(instrumentId);
            st.orderBook.save(out);
            st.rfq.save(out);
            out.putLong(st.lastFillId).putInt(st.recentNext).putLong(st.srcSeq).putBoolean(st.dirty)
                    .putLong(st.lastEmitMillis);
            for (final long recent : st.recent) {
                out.putLong(recent);
            }
        });
        out.putLong(lastRfqTradeId).putLong(lastRfqId).putLong(lastRfqQuoteId);
        return out.toByteArray();
    }

    /// Restores a state saved by [#saveState], or one saved before T-0307, whose single set of figures
    /// per instrument becomes the order-book part (only order-book trades were counted then).
    @Override
    public void restoreState(final byte[] state) {
        StateCodec in = StateCodec.reader(state);
        orders.clear();
        pending.clear();
        fillSlots.clear();
        stats.clear();
        dirty.clear();
        lastRfqTradeId = MISSING;
        lastRfqId = MISSING;
        lastRfqQuoteId = MISSING;
        int first = in.getInt();
        boolean withIds = first == STATE_FORMAT_WITH_IDS;
        boolean perMechanism = withIds || first == STATE_FORMAT_PER_MECHANISM;
        restoreOrders(in, perMechanism ? in.getInt() : first, perMechanism, withIds);
        restoreRing(in, perMechanism);
        restoreStats(in, perMechanism);
        if (perMechanism) {
            lastRfqTradeId = in.getLong();
            lastRfqId = in.getLong();
            lastRfqQuoteId = in.getLong();
        }
    }

    /// The order join and the reports waiting for it, as [#saveState] wrote them.
    private void restoreOrders(final StateCodec in, final int orderCount, final boolean perMechanism,
            final boolean withIds) {
        for (int i = 0; i < orderCount; i++) {
            orders.put(in.getLong(), in.getLong());
        }
        int pendingCount = in.getInt();
        for (int i = 0; i < pendingCount; i++) {
            long orderId = in.getLong();
            int execType = in.getInt();
            long price = in.getLong();
            long qty = in.getLong();
            long leaves = in.getLong();
            long fillId = in.getLong();
            long srcSeq = in.getLong();
            long timeMs = perMechanism ? in.getLong() : 0L;
            // T-0524: a state saved before kept no identity; its reports were the event log's, known by their index.
            EventId id = withIds ? new EventId(in.getString(), in.getLong(), in.getInt(), in.getLong(), in.getInt())
                    : EventId.ofQueue(EventId.QUEUE_MATCHING, srcSeq);
            pending.addLast(new Report(orderId, execType, price, qty, leaves, fillId, srcSeq, timeMs, id));
        }
    }

    /// The fill history and its slots, as [#saveState] wrote them.
    private void restoreRing(final StateCodec in, final boolean perMechanism) {
        int savedCapacity = in.getInt();
        int savedNext = in.getInt();
        if (savedCapacity != ringFillId.length) {
            throw new IllegalStateException("Saved fill history capacity " + savedCapacity
                    + " differs from the configured " + ringFillId.length);
        }
        ringNext = savedNext;
        for (int i = 0; i < ringFillId.length; i++) {
            ringFillId[i] = in.getLong();
            ringInstrument[i] = in.getInt();
            ringPx[i] = in.getLong();
            ringQty[i] = in.getLong();
            ringBusted[i] = in.getBoolean();
            ringBuyOrder[i] = in.getLong();
            ringSellOrder[i] = in.getLong();
            ringTimeMs[i] = perMechanism ? in.getLong() : 0L;
        }
        int slotCount = in.getInt();
        for (int i = 0; i < slotCount; i++) {
            fillSlots.put(in.getLong(), in.getLong());
        }
    }

    /// Each instrument's figures, as [#saveState] wrote them.
    private void restoreStats(final StateCodec in, final boolean perMechanism) {
        int statCount = in.getInt();
        for (int i = 0; i < statCount; i++) {
            int instrumentId = in.getInt();
            Stats st = new Stats();
            if (perMechanism) {
                st.orderBook.restore(in);
                st.rfq.restore(in);
            } else {
                st.orderBook.restoreBeforePerMechanism(in);
            }
            st.lastFillId = in.getLong();
            st.recentNext = in.getInt();
            st.srcSeq = in.getLong();
            st.dirty = in.getBoolean();
            st.lastEmitMillis = in.getLong();
            for (int r = 0; r < RECENT_FILLS; r++) {
                st.recent[r] = in.getLong();
            }
            stats.put(instrumentId, st);
            if (st.dirty) {
                dirty.addInt(instrumentId);
            }
        }
    }

    private void onCommand(final CommandLogRecord record, final FeedSink sink) {
        MatchingCommand command;
        try {
            command = codec.decodeCommand(ByteBuffer.wrap(record.payloadCopy()), 0);
        } catch (final RuntimeException e) {
            LOG.warn("Undecodable command-log record seq={}: {}", record.sequenceNumber(), e.toString());
            return;
        }
        if (command.commandType() != CommandType.NEW_ORDER.wireValue()) {
            return;
        }
        long orderId = command.orderId();
        orders.put(orderId, ((long) command.instrumentId() << 8) | (command.side() & 0xFF));
        if (!pending.isEmpty()) {
            resolvePending(orderId, sink);
        }
    }

    private void onReport(final Report report, final FeedSink sink) {
        int execType = report.execType();
        if (execType == ExecType.BUST_CANCEL.wireValue()) {
            appendAdjustment(report, sink);
            bust(report.fillId(), report.srcSeq());
        } else if (execType == ExecType.BUST_CORRECT.wireValue()) {
            appendAdjustment(report, sink);
            correct(report.fillId(), report.price(), report.qty(), report.srcSeq());
        } else if ((execType == ExecType.FILL.wireValue() || execType == ExecType.PARTIAL_FILL.wireValue())
                && report.qty() > 0) {
            long order = orders.get(report.orderId());
            if (order == MISSING) {
                park(report);
                return;
            }
            int instrumentId = (int) (order >>> 8);
            int side = (int) (order & 0xFF);
            appendTrade(report, instrumentId, side, sink);
            long fillId = report.fillId();
            if (fillId != 0 && fillSlots.get(fillId) != MISSING) {
                noteSide(slotOf(fillId), report.orderId(), side); // the trade's other side, already counted
            } else {
                fill(instrumentId, side, report.price(), report.qty(), fillId, report.srcSeq(), report.timeMs());
                if (fillId != 0) {
                    noteSide(slotOf(fillId), report.orderId(), side);
                }
            }
            retireIfDone(report.orderId(), report.leaves());
        } else if (execType == ExecType.CANCELLED.wireValue() || execType == ExecType.REJECTED.wireValue()
                || execType == ExecType.EXPIRED.wireValue()) {
            orders.remove(report.orderId());
        }
    }

    /// A bust or correction report: its order has left the join, so the instrument and side come from
    /// the remembered fill (instrument and side 0 once the fill is older than the history).
    private void appendAdjustment(final Report report, final FeedSink sink) {
        int slot = slotOf(report.fillId());
        int instrumentId = 0;
        int side = 0;
        if (slot >= 0) {
            instrumentId = ringInstrument[slot];
            side = ringSellOrder[slot] == report.orderId() ? Side.SELL.wireValue() : Side.BUY.wireValue();
        }
        appendTrade(report, instrumentId, side, sink);
    }

    private void appendTrade(final Report report, final int instrumentId, final int side, final FeedSink sink) {
        sink.append(TRADES, Integer.toString(instrumentId),
                FeedRow.builder(TRADE_VERSION, report.srcSeq(), clock.getAsLong())
                        .string("mechanism", ORDER_BOOK)
                        .string("eventId", report.id().text())
                        .string("incarnation", Long.toHexString(report.id().incarnation()))
                        .int64("shard", report.id().shard())
                        .int64("commandNo", report.id().commandNumber())
                        .int64("n", report.id().count())
                        .int64("instrumentId", instrumentId)
                        .int64("orderId", report.orderId())
                        .string("side", side == Side.SELL.wireValue() ? "SELL" : "BUY")
                        .string("execType", execTypeName(report.execType()))
                        .int64("fillId", report.fillId())
                        .string("px", PriceScale.format(report.price()))
                        .int64("qty", report.qty())
                        .int64("leavesQty", report.leaves())
                        .build());
    }

    /// One leg of an RFQ trade: a `trades` record, and the trade counted on its first leg read.
    private void onRfqLeg(final RfqEvent event, final long srcSeq, final FeedSink sink) {
        int instrumentId = event.instrumentId();
        EventId id = rfqEventIds.of(srcSeq);
        sink.append(TRADES, Integer.toString(instrumentId),
                FeedRow.builder(TRADE_VERSION, srcSeq, clock.getAsLong())
                        .string("mechanism", RFQ)
                        .string("eventId", id.text())
                        .string("incarnation", Long.toHexString(id.incarnation()))
                        .int64("shard", id.shard())
                        .int64("commandNo", id.commandNumber())
                        .int64("n", id.count())
                        .int64("instrumentId", instrumentId)
                        .string("side", event.side() == Side.SELL.wireValue() ? "SELL" : "BUY")
                        .string("execType", ExecType.FILL.name())
                        .int64("tradeId", event.tradeId())
                        .int64("rfqId", event.rfqId())
                        .int64("quoteId", event.quoteId())
                        .string("px", PriceScale.format(event.price()))
                        .int64("qty", event.quantity())
                        .int64("leavesQty", 0L)
                        .build());
        if (event.quantity() <= 0) {
            return;
        }
        if (event.tradeId() == lastRfqTradeId && event.rfqId() == lastRfqId && event.quoteId() == lastRfqQuoteId) {
            return; // the trade's other leg, already counted
        }
        lastRfqTradeId = event.tradeId();
        lastRfqId = event.rfqId();
        lastRfqQuoteId = event.quoteId();
        long timeMs = event.transactTimeMs() > 0 ? event.transactTimeMs() : clock.getAsLong();
        Stats s = statsOf(instrumentId);
        s.rfq.add(event.price(), event.quantity(), timeMs);
        touch(instrumentId, s, srcSeq);
    }

    /// Clears one mechanism's part of every instrument after its source's reset, keeping the other's.
    /// A row left with neither part is deleted; one whose other part remains is emitted again. With no
    /// other part anywhere the whole table is cleared, as before T-0307.
    private void resetPart(final boolean orderBook, final FeedSink sink) {
        boolean otherPresent = false;
        for (final Stats s : stats.values()) {
            otherPresent |= (orderBook ? s.rfq : s.orderBook).present;
        }
        if (!otherPresent) {
            stats.clear();
            dirty.clear();
            sink.clear(ENTITY);
            return;
        }
        IntArrayList ids = new IntArrayList();
        stats.forEach((instrumentId, s) -> ids.addInt(instrumentId));
        for (int i = 0; i < ids.size(); i++) {
            resetInstrumentPart(ids.getInt(i), orderBook, sink);
        }
        int kept = 0;
        for (int i = 0; i < dirty.size(); i++) {
            int instrumentId = dirty.getInt(i);
            if (stats.containsKey(instrumentId)) {
                dirty.setInt(kept++, instrumentId);
            }
        }
        while (dirty.size() > kept) {
            dirty.removeAt(dirty.size() - 1);
        }
    }

    /// Clears one mechanism's part of one instrument: deletes its row when the other part is absent,
    /// and emits it again when the cleared part held figures.
    private void resetInstrumentPart(final int instrumentId, final boolean orderBook, final FeedSink sink) {
        Stats s = stats.get(instrumentId);
        Part cleared = orderBook ? s.orderBook : s.rfq;
        Part other = orderBook ? s.rfq : s.orderBook;
        boolean had = cleared.present;
        cleared.clear();
        if (orderBook) {
            s.lastFillId = 0L;
            Arrays.fill(s.recent, 0L);
            s.recentNext = 0;
        }
        if (!other.present) {
            stats.remove(instrumentId);
            sink.delete(ENTITY, Integer.toString(instrumentId));
        } else if (had) {
            s.lastEmitMillis = NEVER_EMITTED;
            touch(instrumentId, s, s.srcSeq);
        }
    }

    private static String execTypeName(final int wire) {
        for (final ExecType type : ExecType.values()) {
            if (type.wireValue() == wire) {
                return type.name();
            }
        }
        return Integer.toString(wire);
    }

    private void noteSide(final int slot, final long orderId, final int side) {
        if (slot < 0) {
            return;
        }
        if (side == Side.SELL.wireValue()) {
            ringSellOrder[slot] = orderId;
        } else {
            ringBuyOrder[slot] = orderId;
        }
    }

    private void fill(final int instrumentId, final int side, final long price, final long qty, final long fillId,
            final long srcSeq, final long timeMs) {
        if (fillId == 0 && side != Side.BUY.wireValue()) {
            return; // auction fill: counted on its buy side
        }
        Stats s = statsOf(instrumentId);
        s.orderBook.add(price, qty, timeMs);
        s.lastFillId = fillId;
        if (fillId != 0) {
            remember(fillId, instrumentId, price, qty, timeMs);
            s.recent[s.recentNext] = fillId;
            s.recentNext = (s.recentNext + 1) % RECENT_FILLS;
        }
        touch(instrumentId, s, srcSeq);
    }

    private void bust(final long fillId, final long srcSeq) {
        int slot = slotOf(fillId);
        if (slot < 0) {
            if (fillId != 0) {
                LOG.warn("Bust of fill {} which is not in the fill history (older than it); skipped", fillId);
            }
            return;
        }
        if (ringBusted[slot]) {
            return; // the trade's other side
        }
        ringBusted[slot] = true;
        int instrumentId = ringInstrument[slot];
        Stats s = statsOf(instrumentId);
        Part book = s.orderBook;
        book.tradeCount--;
        book.volume -= ringQty[slot];
        book.notional -= (double) ringPx[slot] * ringQty[slot];
        if (s.lastFillId == fillId) {
            restoreLast(s);
        }
        touch(instrumentId, s, srcSeq);
    }

    private void correct(final long originalFillId, final long price, final long qty, final long srcSeq) {
        long correctedFillId = originalFillId ^ Long.MIN_VALUE;
        if (fillSlots.get(correctedFillId) != MISSING) {
            return; // the trade's other side
        }
        int original = slotOf(originalFillId);
        if (original < 0 || ringBusted[original]) {
            LOG.warn("Correction of fill {} which is not in the fill history; skipped", originalFillId);
            return;
        }
        int instrumentId = ringInstrument[original];
        Stats s = statsOf(instrumentId);
        Part book = s.orderBook;
        book.volume += qty - ringQty[original];
        book.notional += (double) price * qty - (double) ringPx[original] * ringQty[original];
        ringBusted[original] = true;
        long buyOrder = ringBuyOrder[original];
        long sellOrder = ringSellOrder[original];
        remember(correctedFillId, instrumentId, price, qty, ringTimeMs[original]);
        int corrected = slotOf(correctedFillId);
        ringBuyOrder[corrected] = buyOrder;
        ringSellOrder[corrected] = sellOrder;
        for (int i = 0; i < RECENT_FILLS; i++) {
            if (s.recent[i] == originalFillId) {
                s.recent[i] = correctedFillId;
            }
        }
        if (s.lastFillId == originalFillId) {
            s.lastFillId = correctedFillId;
            book.lastPx = price;
            book.lastQty = qty;
        }
        touch(instrumentId, s, srcSeq);
    }

    /// After a bust of the last trade: the most recent unbusted fill still in the history, or none.
    private void restoreLast(final Stats s) {
        Part book = s.orderBook;
        book.lastPx = 0L;
        book.lastQty = 0L;
        book.lastTimeMs = 0L;
        s.lastFillId = 0L;
        for (int back = 1; back <= RECENT_FILLS; back++) {
            long fillId = s.recent[Math.floorMod(s.recentNext - back, RECENT_FILLS)];
            int slot = fillId == 0 ? -1 : slotOf(fillId); // -1 once evicted from the history
            if (slot >= 0 && !ringBusted[slot]) {
                book.lastPx = ringPx[slot];
                book.lastQty = ringQty[slot];
                book.lastTimeMs = ringTimeMs[slot];
                s.lastFillId = fillId;
                return;
            }
        }
    }

    private void remember(final long fillId, final int instrumentId, final long price, final long qty,
            final long timeMs) {
        int slot = ringNext;
        ringNext = (ringNext + 1) % ringFillId.length;
        if (fillSlots.get(ringFillId[slot]) == slot) {
            fillSlots.remove(ringFillId[slot]); // evict the oldest fill
        }
        ringFillId[slot] = fillId;
        ringInstrument[slot] = instrumentId;
        ringPx[slot] = price;
        ringQty[slot] = qty;
        ringTimeMs[slot] = timeMs;
        ringBusted[slot] = false;
        ringBuyOrder[slot] = 0L;
        ringSellOrder[slot] = 0L;
        fillSlots.put(fillId, slot);
    }

    private int slotOf(final long fillId) {
        long slot = fillSlots.get(fillId);
        return slot == MISSING ? -1 : (int) slot;
    }

    private void retireIfDone(final long orderId, final long leaves) {
        if (leaves == 0) {
            orders.remove(orderId);
        }
    }

    private void park(final Report report) {
        if (pending.size() >= MAX_PENDING) {
            Report dropped = pending.pollFirst();
            LOG.warn("Trade-stats pending buffer full; dropping a fill of order {} whose command was never read",
                    dropped == null ? 0 : dropped.orderId());
        }
        pending.addLast(report);
    }

    private void resolvePending(final long orderId, final FeedSink sink) {
        int n = pending.size();
        for (int i = 0; i < n; i++) {
            Report event = pending.pollFirst();
            if (event.orderId() == orderId) {
                onReport(event, sink);
            } else {
                pending.addLast(event);
            }
        }
    }

    private Stats statsOf(final int instrumentId) {
        Stats s = stats.get(instrumentId);
        if (s == null) {
            s = new Stats();
            stats.put(instrumentId, s);
        }
        return s;
    }

    private void touch(final int instrumentId, final Stats s, final long srcSeq) {
        s.srcSeq = srcSeq;
        if (!s.dirty) {
            s.dirty = true;
            dirty.addInt(instrumentId);
        }
    }

    private void flush(final long nowMillis, final FeedSink sink) {
        int kept = 0;
        for (int i = 0; i < dirty.size(); i++) {
            int instrumentId = dirty.getInt(i);
            Stats s = stats.get(instrumentId);
            if (nowMillis - s.lastEmitMillis >= intervalMillis) {
                Part book = s.orderBook;
                Part rfq = s.rfq;
                long volume = book.volume + rfq.volume;
                double notional = book.notional + rfq.notional;
                Part last = rfq.lastQty != 0 && (book.lastQty == 0 || rfq.lastTimeMs > book.lastTimeMs)
                        ? rfq : book;
                sink.upsert(ENTITY, Integer.toString(instrumentId),
                        FeedRow.builder(ROW_VERSION, s.srcSeq, clock.getAsLong())
                                .int64("instrumentId", instrumentId)
                                .int64("tradeCount", book.tradeCount + rfq.tradeCount)
                                .int64("volume", volume)
                                .string("vwap", PriceScale.format(volume == 0 ? 0L : Math.round(notional / volume)))
                                .string("lastPx", PriceScale.format(last.lastPx))
                                .int64("lastQty", last.lastQty)
                                .build());
                s.lastEmitMillis = nowMillis;
                s.dirty = false;
            } else {
                dirty.setInt(kept++, instrumentId);
            }
        }
        while (dirty.size() > kept) {
            dirty.removeAt(dirty.size() - 1);
        }
    }

    /// One instrument's statistics: a part per mechanism, and the order book's recent fills.
    private static final class Stats {
        private final Part orderBook = new Part();
        private final Part rfq = new Part();
        private long lastFillId;
        private final long[] recent = new long[RECENT_FILLS];
        private int recentNext;
        private long srcSeq;
        private boolean dirty;
        private long lastEmitMillis = NEVER_EMITTED;
    }

    /// One mechanism's figures for one instrument.
    private static final class Part {
        private long tradeCount;
        private long volume;
        private double notional;
        private long lastPx;
        private long lastQty;
        /// The last trade's time, epoch millis.
        private long lastTimeMs;
        /// Whether the mechanism has counted a trade of the instrument since its source's last reset.
        private boolean present;

        private void add(final long price, final long qty, final long timeMs) {
            tradeCount++;
            volume += qty;
            notional += (double) price * qty;
            lastPx = price;
            lastQty = qty;
            lastTimeMs = timeMs;
            present = true;
        }

        private void clear() {
            tradeCount = 0L;
            volume = 0L;
            notional = 0.0;
            lastPx = 0L;
            lastQty = 0L;
            lastTimeMs = 0L;
            present = false;
        }

        private void save(final StateCodec out) {
            out.putLong(tradeCount).putLong(volume).putDouble(notional).putLong(lastPx).putLong(lastQty)
                    .putLong(lastTimeMs).putBoolean(present);
        }

        private void restore(final StateCodec in) {
            tradeCount = in.getLong();
            volume = in.getLong();
            notional = in.getDouble();
            lastPx = in.getLong();
            lastQty = in.getLong();
            lastTimeMs = in.getLong();
            present = in.getBoolean();
        }

        /// The figures of a state saved before T-0307, without the last trade's time.
        private void restoreBeforePerMechanism(final StateCodec in) {
            tradeCount = in.getLong();
            volume = in.getLong();
            notional = in.getDouble();
            lastPx = in.getLong();
            lastQty = in.getLong();
            lastTimeMs = 0L;
            present = true;
        }
    }

    /// One execution report; parked while its order's command has not been read.
    private record Report(long orderId, int execType, long price, long qty, long leaves, long fillId,
            long srcSeq, long timeMs, EventId id) {
    }
}
