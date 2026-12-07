/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.TradingDates;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueIds;

/// T-0606 (ADR 064, section 3): pairs a trade's two fill records into one [DropCopyReport].
///
/// A trade is the two fill records with the same fill id, of one command on a matching cluster (both are in one
/// shard's output, one after the other) or of one instrument off a cluster, paired whatever their firms. The first
/// is the aggressor's; in an auction, which has none, the buy leg comes first and stands in for it. Every field
/// comes from the records (the engine writes each fill's order's `ClOrdID`, `ExecInst` flags, firm and time into
/// it), the account's name from membership and the symbol from reference data: no order context is read.
///
/// Thread safety: one thread (the reader of the output, or a gateway's outbound poller).
public final class DropCopyPairer {

    /// Where the paired trades go.
    @FunctionalInterface
    public interface Sink {

        /// One trade, paired.
        ///
        /// @param report the trade
        void onReport(DropCopyReport report);
    }

    /// No shard: the events do not come from a matching cluster.
    public static final int NO_SHARD = -1;

    /// The first leg of a trade, while the second is awaited.
    private record Leg(long orderId, int side, String clOrdId, int accountId, int firmId, int execInstFlags,
            long price, long quantity, long cumQty, long leavesQty, long timeNs, int instrumentId, long recordNumber) {
    }

    /// A leg's key: the shard (or [#NO_SHARD]) and the fill id.
    private record Key(int shard, long fillId) {
    }

    private final @Nullable MembershipService members;
    private final @Nullable InstrumentService instruments;
    private final VenueClock clock;
    private final @Nullable TradingDates dates;
    private final Sink sink;
    private final Map<Key, Leg> waiting = new HashMap<>();

    /// Creates a pairer.
    ///
    /// @param membersArg where account names come from, or `null` (no account is sent)
    /// @param instrumentsArg where symbols come from, or `null` (the instrument id is the symbol)
    /// @param clockArg the venue clock, to turn a fill's real time into venue time
    /// @param datesArg the trading dates, or `null` (the UTC date)
    /// @param sinkArg where the paired trades go
    public DropCopyPairer(final @Nullable MembershipService membersArg,
            final @Nullable InstrumentService instrumentsArg, final VenueClock clockArg,
            final @Nullable TradingDates datesArg, final Sink sinkArg) {
        this.members = membersArg;
        this.instruments = instrumentsArg;
        this.clock = clockArg;
        this.dates = datesArg;
        this.sink = sinkArg;
    }

    /// One event read: a fill is kept until its trade's other leg comes, and the two are reported.
    ///
    /// @param event the event (a flyweight may be reused after the call)
    /// @param shard the shard whose output it was read from, or [#NO_SHARD]
    /// @param incarnation its record's log incarnation (0 off a cluster)
    /// @param recordNumber its record's number in the shard's output (0 off a cluster)
    public void onEvent(final MatchingEvent event, final int shard, final long incarnation, final long recordNumber) {
        int execType = event.execType();
        if (event.eventType() != 1 || event.fillId() == 0L
                || (execType != ExecType.FILL.wireValue() && execType != ExecType.PARTIAL_FILL.wireValue())) {
            return;
        }
        Key key = new Key(shard, event.fillId());
        Leg first = waiting.remove(key);
        Leg leg = new Leg(event.orderId(), event.side(), event.clOrdId(), event.accountId(), event.firmId(),
                event.execInstFlags(), event.fillPrice(), event.fillQuantity(), event.cumulativeQuantity(),
                event.leavesQuantity(), event.executionTimestampNs(), event.instrumentId(), recordNumber);
        if (first == null) {
            waiting.put(key, leg);
            return;
        }
        sink.onReport(report(first, leg, shard, incarnation, event.fillId()));
    }

    /// Forgets the first legs that wait (a test venue's reset).
    public void clear() {
        waiting.clear();
    }

    /// How many first legs wait for their second (a test's check that none is left over).
    ///
    /// @return the count
    int waiting() {
        return waiting.size();
    }

    private DropCopyReport report(final Leg first, final Leg second, final int shard, final long incarnation,
            final long fillId) {
        long realTimeNs = first.timeNs();
        long venueMs = clock.venueMillisAt(realTimeNs / 1_000_000L);
        int instrumentId = first.instrumentId();
        DropCopyTradeRecord trade = new DropCopyTradeRecord(0, first.price(), first.quantity(), venueMs,
                first.firmId(), second.firmId(), symbol(instrumentId), side(first), side(second),
                DropCopyTradeRecord.ORDER_BOOK, fillId, 0L, false, incarnation);
        String reportId = shard == NO_SHARD ? Long.toString(fillId)
                : VenueIds.execId(incarnation, shard, first.recordNumber());
        return new DropCopyReport(trade, reportId, realTimeNs, instrumentId, tradeDate(instrumentId, venueMs));
    }

    private DropCopyTradeRecord.DropCopySideSnapshot side(final Leg leg) {
        return new DropCopyTradeRecord.DropCopySideSnapshot(leg.side(), leg.orderId(), leg.clOrdId(), leg.cumQty(),
                leg.leavesQty(), accountName(leg.accountId()), leg.execInstFlags(), leg.leavesQty() == 0 ? '2' : '1');
    }

    private @Nullable String accountName(final int accountId) {
        MembershipService known = members;
        if (known == null || accountId <= 0) {
            return null;
        }
        return known.findAccount(accountId).map(Account::name).orElse(null);
    }

    private String symbol(final int instrumentId) {
        InstrumentService known = instruments;
        if (known == null) {
            return Integer.toString(instrumentId);
        }
        return known.findInstrument(instrumentId).map(Instrument::symbol).orElse(Integer.toString(instrumentId));
    }

    /// The trading date of an instrument at a venue time, as an ExecutionReport's: by the trading dates, or the
    /// UTC date without them.
    ///
    /// @param dates the trading dates, or `null`
    /// @param instrumentId the instrument
    /// @param venueMs venue time, epoch milliseconds
    /// @return the date
    static LocalDate tradeDate(final @Nullable TradingDates dates, final int instrumentId, final long venueMs) {
        Instant at = Instant.ofEpochMilli(venueMs);
        return dates == null ? LocalDate.ofInstant(at, ZoneOffset.UTC) : dates.tradingDateAt(instrumentId, at);
    }

    private LocalDate tradeDate(final int instrumentId, final long venueMs) {
        return tradeDate(dates, instrumentId, venueMs);
    }
}
