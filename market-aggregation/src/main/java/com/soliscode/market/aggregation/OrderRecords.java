/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.TreeMap;
import java.util.TreeSet;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.AggregationException.Reason;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.cluster.ClientBlockReader;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

/// T-0539 (ADR 055, sections 4 to 6) — a replica's state: the record of every client order that is
/// open, and for each shard the place of the last output record applied.
///
/// The state is a function of what was applied: two instances that started equal and were given
/// the same records of each shard, in each shard's order, are equal, whatever the order between
/// shards. What differs between such instances (the counts of reports passed by and of clashes) is
/// kept apart, and is not part of the state or of a checkpoint.
///
/// Thread safety: none; one applying thread.
public final class OrderRecords {

    private static final Logger LOG = LoggerFactory.getLogger(OrderRecords.class);

    private final int shardCount;
    /// Every record, by its name: the shard, then the number of its entry's first output record.
    private final NavigableMap<Name, OrderRecord> records = new TreeMap<>();
    private final Totals totals = new Totals();
    private final BlockStates blockStates = new BlockStates();
    /// T-0523 (ADR 061): the venue marks, the outstanding venue commands and each shard's day.
    private final VenueCommands venueCommands;
    /// For each shard, the open records of an order id. More than one is a clash (section 5).
    private final List<Map<Long, List<OrderRecord>>> byOrderId = new ArrayList<>();
    private final Map<Key, List<OrderRecord>> byKey = new HashMap<>();
    private final @Nullable Place[] places;
    /// T-0617 (ADR 067, section 10): the place of the last record of RFQ's output applied, `null` before any.
    private @Nullable Place rfqPlace;
    /// The instruments marked as moved (section 6): the shard that fenced it, and the instrument.
    private final NavigableSet<Moved> moved = new TreeSet<>();
    /// The shards that this state is incomplete from, each with its first record's number.
    private final NavigableMap<Integer, Long> incompleteFrom = new TreeMap<>();
    private final long[] reportsPassedBy;
    private final long[] clashes;
    /// T-0543 (ADR 056, section 3): what a gateway reads back beside the records.
    private final ReadBackState readBack;

    /// A record's name.
    ///
    /// @param shard the shard whose log holds the order's entry
    /// @param firstRecordNumber the number of the entry's first output record
    public record Name(int shard, long firstRecordNumber) implements Comparable<Name> {

        @Override
        public int compareTo(final Name other) {
            int byShard = Integer.compare(shard, other.shard);
            return byShard != 0 ? byShard : Long.compare(firstRecordNumber, other.firstRecordNumber);
        }
    }

    /// The key that a client names an order by (section 5): unique within a session.
    ///
    /// @param senderCompId the session's `SenderCompID`
    /// @param clOrdId the order's current `ClOrdID`
    public record Key(String senderCompId, String clOrdId) {
    }

    /// An instrument that a shard has stopped taking for a move.
    ///
    /// @param shard the shard that fenced it
    /// @param instrumentId the instrument
    public record Moved(int shard, int instrumentId) implements Comparable<Moved> {

        @Override
        public int compareTo(final Moved other) {
            int byShard = Integer.compare(shard, other.shard);
            return byShard != 0 ? byShard : Integer.compare(instrumentId, other.instrumentId);
        }
    }

    /// Creates an empty state, with the default retention of used `ClOrdID`s and hold of reports.
    ///
    /// @param shardCountArg how many shards the replica reads
    public OrderRecords(final int shardCountArg) {
        this(shardCountArg, ReadBackState.DEFAULT_CLORDID_RETENTION_NANOS, ReadBackState.DEFAULT_REPORT_HOLD_NANOS);
    }

    /// Creates an empty state.
    ///
    /// @param shardCountArg how many shards the replica reads
    /// @param clOrdIdRetentionNanos how long a used `ClOrdID` is kept after its order closed
    /// @param reportHoldNanos how long a report is held in a logged-on session's tail
    public OrderRecords(final int shardCountArg, final long clOrdIdRetentionNanos, final long reportHoldNanos) {
        this.readBack = new ReadBackState(shardCountArg, clOrdIdRetentionNanos, reportHoldNanos);
        this.shardCount = shardCountArg;
        this.venueCommands = new VenueCommands(shardCountArg);
        this.places = new Place[shardCountArg];
        this.reportsPassedBy = new long[shardCountArg];
        this.clashes = new long[shardCountArg];
        for (int shard = 0; shard < shardCountArg; shard++) {
            byOrderId.add(new HashMap<>());
        }
    }

    /// How many shards the state has.
    ///
    /// @return the shard count
    public int shardCount() {
        return shardCount;
    }

    /// T-0543: what a gateway reads back beside the records: the used `ClOrdID`s, the producers,
    /// the sessions and their report tails.
    ///
    /// @return that part of the state
    public ReadBackState readBack() {
        return readBack;
    }

    /// T-0584 (ADR 058, section 2): the totals that the records make.
    ///
    /// @return the totals
    public Totals totals() {
        return totals;
    }

    /// T-0587 (ADR 059, section 6): the blocks and breach states that the shards' records hold.
    ///
    /// @return the blocks and breach states
    public BlockStates blockStates() {
        return blockStates;
    }

    /// T-0523 (ADR 061, sections 1 and 2): the venue marks and outstanding venue commands that the
    /// shards' records hold, and each shard's day.
    ///
    /// @return the venue commands' tables
    public VenueCommands venueCommands() {
        return venueCommands;
    }

    /// Whether an output record is the first of its entry that this state meets: its log position
    /// is not that of the last record applied in its shard. Only then does its entry's client block
    /// make a record; the entry comes again with each of its later records, after a restart from a
    /// checkpoint written between them too.
    ///
    /// @param shard the shard, as the replica numbers it
    /// @param place the output record
    /// @return `true` for the first record of an entry
    public boolean firstOfEntry(final int shard, final Place place) {
        Place last = places[shard];
        return last == null || last.logPosition() != place.logPosition();
    }

    /// Makes the record of an order, from the first output record of its entry and the entry's
    /// client block. A clash by key or by order id never overwrites: both records are kept.
    ///
    /// @param origin the first output record of the entry, and the entry's sender
    /// @param senderCompId the session's `SenderCompID`, or `null` if the block has none
    /// @param clOrdId the order's `ClOrdID`
    /// @param block the client block's bytes; kept, not copied
    /// @param suspended whether the order entered suspended
    /// @param quantity the order's quantity
    /// @return the record
    public OrderRecord open(final OrderRecord.Origin origin, final @Nullable String senderCompId,
            final String clOrdId, final byte[] block, final boolean suspended, final long quantity) {
        OrderRecord record = new OrderRecord(origin, senderCompId == null ? "" : senderCompId, clOrdId, block,
                suspended, quantity);
        add(record, true);
        readBack.used(record.shard(), record.senderCompId(), clOrdId, record.orderId(), origin.producerId());
        return record;
    }

    /// Puts back a record that a checkpoint held.
    void restore(final OrderRecord record) {
        add(record, false);
    }

    private void add(final OrderRecord record, final boolean count) {
        Name name = new Name(record.shard(), record.firstRecordNumber());
        if (records.putIfAbsent(name, record) != null) {
            throw new AggregationException(Reason.BAD_RECORD, "two orders with the first output record "
                    + record.firstRecordNumber() + " of shard " + record.shard());
        }
        List<OrderRecord> sameId = byOrderId.get(record.shard()).computeIfAbsent(record.orderId(),
                id -> new ArrayList<>(1));
        List<OrderRecord> sameKey = byKey.computeIfAbsent(key(record), key -> new ArrayList<>(1));
        if (count && (!sameId.isEmpty() || !sameKey.isEmpty())) {
            clashes[record.shard()]++;
            OrderRecord other = sameId.isEmpty() ? sameKey.get(0) : sameId.get(0);
            LOG.warn("An order's {} is that of an open order: shard {} record {} (order id {}), and shard {} "
                    + "record {} (order id {}). Both records are kept.", sameId.isEmpty() ? "ClOrdID" : "order id",
                    record.shard(), record.firstRecordNumber(), record.orderId(), other.shard(),
                    other.firstRecordNumber(), other.orderId());
        }
        sameId.add(record);
        sameKey.add(record);
        if (count) {
            totals.open(record.counted()); // a restored record's counts are in the restored totals
        }
    }

    /// Applies an execution report of a shard's output to the order's record (section 4's table),
    /// and adds it to the report tail of the order's session (T-0543, ADR 056 section 3). A report
    /// for an order without a record is counted and passed by.
    ///
    /// - The report's `ClOrdID` is that of the request that made it: it is a used one.
    /// - The engine's refusal of a cancel or a replace changes nothing of the order. It is in the
    ///   tail if its record has the refused request's `ClOrdID`; one with none is the refusal of a
    ///   cancel that the venue made itself, for which no reply is made.
    /// - An accepted replace's block becomes the record's at the first record of the replace's
    ///   entry that shows that it was accepted: a fill that the replace itself made, or its report.
    /// - A fill adds its quantity and value, and a bust of a fill takes them back.
    ///
    /// @param shard the shard whose output reports it
    /// @param place the report's output record
    /// @param event the report
    /// @param entry the record's entry in the shard's log
    /// @param record the output record's bytes, header included; kept in the tail, not copied
    /// @param replaceBlock the client block of the entry, if the entry is a replace of this order
    ///        with a block; else `null`
    /// @param replaceClOrdId that block's `ClOrdID`, or empty
    /// @throws AggregationException if two open records of the shard have the order id
    public void report(final int shard, final Place place, final MatchingEvent event,
            final ClientBlockReader.Entry entry, final byte[] record, final byte @Nullable [] replaceBlock,
            final String replaceClOrdId) {
        long orderId = event.orderId();
        List<OrderRecord> found = byOrderId.get(shard).get(orderId);
        if (found == null || found.isEmpty()) {
            reportsPassedBy[shard]++;
            return;
        }
        if (found.size() > 1) {
            throw new AggregationException(Reason.AMBIGUOUS_ORDER, "a report of shard " + shard + " names order id "
                    + orderId + ", which two open records have: first output records "
                    + found.get(0).firstRecordNumber() + " and " + found.get(1).firstRecordNumber());
        }
        OrderRecord order = found.get(0);
        String requestClOrdId = event.clOrdId();
        ClientBlock.Order block = entry.block();
        // A report's ClOrdID is its command's echo, which holds 64 bytes of it. An entry with a block for
        // this order has its whole ClOrdID there, and that one was kept at the entry: the echo is
        // kept only for a request with no block (a cancel). T-0606 (ADR 064): a fill carries its own
        // order's ClOrdID, a resting order's too, which is no request's echo: fills are passed over, as
        // before, when only the command's own order's events carried one.
        int reportType = event.execType();
        boolean fill = reportType == ExecType.FILL.wireValue() || reportType == ExecType.PARTIAL_FILL.wireValue();
        if (!fill && !requestClOrdId.isEmpty() && (block == null || block.order().orderId() != orderId)) {
            readBack.used(shard, order.senderCompId(), requestClOrdId, orderId, entry.producerId());
        }
        if (event.refusedCommandType() != 0) {
            if (!requestClOrdId.isEmpty()) {
                tail(shard, place, entry, order, record);
            }
            return;
        }
        int execType = reportType;
        switchBlock(order, place, event, replaceBlock, replaceClOrdId);
        change(order, place, event);
        // A bust's correction, and any type that this release does not write, changes nothing.
        tail(shard, place, entry, order, record);
        if (execType == ExecType.FILL.wireValue() || execType == ExecType.CANCELLED.wireValue()
                || execType == ExecType.EXPIRED.wireValue() || execType == ExecType.REJECTED.wireValue()) {
            end(order);
        }
    }

    /// An accepted replace's block becomes the record's, once for the replace's entry: at a fill
    /// that the replace itself made, or at its report, whichever comes first.
    private void switchBlock(final OrderRecord order, final Place place, final MatchingEvent event,
            final byte @Nullable [] replaceBlock, final String replaceClOrdId) {
        if (replaceBlock != null && order.replacePosition() != place.logPosition()
                && (event.isReplaceFill() || event.execType() == ExecType.REPLACE.wireValue())) {
            unkey(order);
            totals.close(order.counted());
            order.switchTo(replaceBlock, replaceClOrdId, place.logPosition());
            totals.open(order.counted());
            key(order, "A replace's ClOrdID");
        }
    }

    /// What a report that is not a refusal changes of the order's quantities and `ClOrdID`.
    private void change(final OrderRecord order, final Place place, final MatchingEvent event) {
        int execType = event.execType();
        if (execType == ExecType.NEW.wireValue()) {
            order.open(event.leavesQuantity());
        } else if (execType == ExecType.PARTIAL_FILL.wireValue() || execType == ExecType.FILL.wireValue()) {
            order.fill(event.fillQuantity(), event.fillPrice());
            order.open(event.leavesQuantity());
            totals.fill(order.filler(), order.shard(), event.fillQuantity(), event.fillPrice());
        } else if (execType == ExecType.REPLACE.wireValue()) {
            if (order.replacePosition() == place.logPosition()) {
                order.open(event.leavesQuantity());
            } else {
                rekey(order, event.clOrdId(), event.leavesQuantity()); // a replace whose entry has no block
            }
        } else if (execType == ExecType.BUST_CANCEL.wireValue()) {
            order.bust(event.fillQuantity(), event.fillPrice());
        }
    }

    private void tail(final int shard, final Place place, final ClientBlockReader.Entry entry,
            final OrderRecord order, final byte[] record) {
        readBack.report(shard, order.senderCompId(), new ReadBackState.Report(place.recordNumber(),
                place.incarnation(), entry.timestamp(), record, ReadBackState.After.of(order)));
    }

    /// Whether an order of a shard has an open record.
    ///
    /// @param shard the shard
    /// @param orderId the order
    /// @return `true` if at least one open record of the shard has the order id
    public boolean hasOpen(final int shard, final long orderId) {
        List<OrderRecord> found = byOrderId.get(shard).get(orderId);
        return found != null && !found.isEmpty();
    }

    /// T-0543 (ADR 056, section 2): a suspended order's end entry: its record ends. An end that
    /// names an order without a record, or one that is not suspended, changes nothing.
    ///
    /// The `ClOrdID` of the client's cancel, which the end carries, is a used one, and closes with
    /// the order.
    ///
    /// @param shard the shard whose log holds the end
    /// @param orderId the order
    /// @param cancelClOrdId the `ClOrdID` of the client's cancel, empty for an expiry
    /// @param producerId the gateway that sent the end
    /// @return whether a record ended
    public boolean endSuspended(final int shard, final long orderId, final String cancelClOrdId,
            final int producerId) {
        List<OrderRecord> found = byOrderId.get(shard).get(orderId);
        if (found == null || found.size() != 1 || !found.get(0).suspended()) {
            return false;
        }
        if (!cancelClOrdId.isEmpty()) {
            readBack.used(shard, found.get(0).senderCompId(), cancelClOrdId, orderId, producerId);
        }
        end(found.get(0));
        return true;
    }

    private void rekey(final OrderRecord record, final String clOrdId, final long leavesQuantity) {
        unkey(record);
        // A replace's report always carries the replace's own ClOrdID; an empty one keeps the old.
        record.replace(clOrdId.isEmpty() ? record.clOrdId() : clOrdId, leavesQuantity);
        // A replace's ClOrdID is cut at 64 bytes in the output: two can then be equal.
        key(record, "A replace's ClOrdID");
    }

    /// Puts a record under its key again, after its `ClOrdID` changed; a clash is counted.
    private void key(final OrderRecord record, final String what) {
        List<OrderRecord> sameKey = byKey.computeIfAbsent(key(record), key -> new ArrayList<>(1));
        if (!sameKey.isEmpty()) {
            clashes[record.shard()]++;
            LOG.warn("{} is that of an open order: shard {} record {} (order id {}), and shard {} "
                    + "record {} (order id {}). Both records are kept.", what, record.shard(),
                    record.firstRecordNumber(), record.orderId(), sameKey.get(0).shard(),
                    sameKey.get(0).firstRecordNumber(), sameKey.get(0).orderId());
        }
        sameKey.add(record);
    }

    private void unkey(final OrderRecord record) {
        Key key = key(record);
        List<OrderRecord> sameKey = byKey.get(key);
        if (sameKey != null) {
            sameKey.remove(record);
            if (sameKey.isEmpty()) {
                byKey.remove(key);
            }
        }
    }

    private void end(final OrderRecord record) {
        totals.close(record.counted());
        records.remove(new Name(record.shard(), record.firstRecordNumber()));
        unkey(record);
        Map<Long, List<OrderRecord>> ids = byOrderId.get(record.shard());
        List<OrderRecord> sameId = ids.get(record.orderId());
        if (sameId != null) {
            sameId.remove(record);
            if (sameId.isEmpty()) {
                ids.remove(record.orderId());
                readBack.closed(record.shard(), record.orderId()); // T-0543: its used ClOrdIDs' retention starts
            }
        }
    }

    /// A shard has stopped taking an instrument for a move (section 6): the records of the
    /// instrument's orders in that shard end, and the instrument is marked as moved.
    ///
    /// @param shard the shard that fenced the instrument
    /// @param instrumentId the instrument
    /// @return how many records ended
    public int fence(final int shard, final int instrumentId) {
        moved.add(new Moved(shard, instrumentId));
        List<OrderRecord> ending = new ArrayList<>();
        for (final OrderRecord record : records.subMap(new Name(shard, Long.MIN_VALUE), true,
                new Name(shard, Long.MAX_VALUE), true).values()) {
            if (record.instrumentId() == instrumentId) {
                ending.add(record);
            }
        }
        for (final OrderRecord record : ending) {
            end(record);
        }
        return ending.size();
    }

    /// Records that an output record was applied: the shard's place moves to it. Called for every
    /// record that is delivered, whatever its kind.
    ///
    /// The shard is the replica's own number for it (its place in the settings), not the number in
    /// the record, which is the cluster's own and is kept in the place for the reader to find it by.
    ///
    /// @param shard the shard, as the replica numbers it
    /// @param place the record
    public void applied(final int shard, final Place place) {
        places[shard] = place;
        totals.placeMoved();
        readBack.applied(shard, place.recordNumber(), place.incarnation());
    }

    /// Puts back a shard's place that a checkpoint held. The incarnations of the shard's records
    /// are restored from the checkpoint themselves.
    void restorePlace(final int shard, final Place place) {
        places[shard] = place;
    }

    /// The place of the last record applied in a shard.
    ///
    /// @param shard the shard
    /// @return the place, or `null` if none was applied
    public @Nullable Place place(final int shard) {
        return places[shard];
    }

    /// T-0617 (ADR 067, section 10): RFQ's source slot in the daily volumes: the one after the matching shards.
    ///
    /// @return the slot, the shard count
    public int rfqSlot() {
        return shardCount;
    }

    /// T-0617 (ADR 067, section 10): one event of RFQ's output, applied: a `TRADE_EXECUTED` leg counts into the
    /// totals under RFQ's producer slot ([Totals#RFQ_PRODUCER]) and RFQ's source slot ([#rfqSlot]), its notional on
    /// the leg's own basis; an `EOD_CUT` marker ends RFQ's slot's day. Every other event only moves RFQ's place.
    /// RFQ's legs do not enter the firms' table.
    ///
    /// @param place the event's record
    /// @param event the event
    public void rfqApplied(final Place place, final RfqEvent event) {
        if (event.eventType() == RfqEvent.TRADE_EXECUTED) {
            totals.fill(new Totals.Filler(event.accountId(), event.instrumentId(), Totals.RFQ_PRODUCER, event.side(),
                    event.notionalBasis()), rfqSlot(), event.quantity(), event.price());
        } else if (event.eventType() == RfqEvent.EOD_CUT) {
            totals.dayEnd(rfqSlot());
        }
        rfqPlace = place;
    }

    /// T-0617: puts back RFQ's place that a checkpoint held.
    void restoreRfqPlace(final Place place) {
        rfqPlace = place;
    }

    /// T-0617 (ADR 067, section 10): the place of the last record of RFQ's output applied.
    ///
    /// @return the place, or `null` if none was applied (or the replica reads no RFQ)
    public @Nullable Place rfqPlace() {
        return rfqPlace;
    }

    /// Marks the state as incomplete from a shard's record: orders whose entries are before it
    /// have no record (section 7). The first mark of a shard stays.
    ///
    /// @param shard the shard
    /// @param firstRecordNumber the first record that the state was read from
    public void incompleteFrom(final int shard, final long firstRecordNumber) {
        incompleteFrom.putIfAbsent(shard, firstRecordNumber);
    }

    /// The shards that the state is incomplete from.
    ///
    /// @return for each such shard, the first record that the state was read from
    public NavigableMap<Integer, Long> incomplete() {
        return Collections.unmodifiableNavigableMap(incompleteFrom);
    }

    /// The instruments marked as moved.
    ///
    /// @return the instruments, by shard
    public NavigableSet<Moved> moved() {
        return Collections.unmodifiableNavigableSet(moved);
    }

    void restoreMoved(final Moved instrument) {
        moved.add(instrument);
    }

    /// Every record, in the order of its name.
    ///
    /// @return the records
    public Collection<OrderRecord> all() {
        return Collections.unmodifiableCollection(records.values());
    }

    /// How many records are open.
    ///
    /// @return the count
    public int size() {
        return records.size();
    }

    /// The open records of a key. More than one is a clash.
    ///
    /// @param senderCompId the session's `SenderCompID`
    /// @param clOrdId the order's current `ClOrdID`
    /// @return the records, empty if none
    public List<OrderRecord> find(final String senderCompId, final String clOrdId) {
        List<OrderRecord> found = byKey.get(new Key(senderCompId, clOrdId));
        return found == null ? List.of() : List.copyOf(found);
    }

    /// How many reports of a shard named an order without a record. Not part of the state.
    ///
    /// @param shard the shard
    /// @return the count
    public long reportsPassedBy(final int shard) {
        return reportsPassedBy[shard];
    }

    /// How many orders of a shard had the key or the order id of an open record when they were
    /// met. Not part of the state.
    ///
    /// @param shard the shard
    /// @return the count
    public long clashes(final int shard) {
        return clashes[shard];
    }

    private static Key key(final OrderRecord record) {
        return new Key(record.senderCompId(), record.clOrdId());
    }
}
