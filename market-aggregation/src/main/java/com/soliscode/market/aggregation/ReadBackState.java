/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

/// T-0543 (ADR 056, section 3) — what a replica keeps, beside the order records, so that a gateway
/// can read its state back: the used `ClOrdID`s, each producer's highest count of order ids and its
/// latest fence record, each session's state in each shard, and each session's report tail.
///
/// All of it is made from the shards' logs. Every time is a shard's own log time, so the order in
/// which the shards are read changes nothing: two instances that were given the same records of
/// each shard hold the same, once each is in its settled form ([#settle]).
///
/// **The tail's rule.** A report leaves a session's tail when the session is logged on in that
/// shard, and an entry of the session's gateway in that shard has a log time more than the hold
/// past the later of the report and the session's logon. A gateway's last entry time only grows
/// while it holds the epoch, so the rule is applied when a tail is touched (a report is added, the
/// session logs on or off, its gateway is fenced) and to every tail by [#settle], which gives the
/// same tails as applying it at each entry. The fence's own entry is not the old gateway's: after a
/// gateway's last entry nothing leaves its sessions' tails.
///
/// Thread safety: none; a replica's one applying thread.
public final class ReadBackState {

    /// The default retention of a used `ClOrdID` after its order closed: 10 minutes.
    public static final long DEFAULT_CLORDID_RETENTION_NANOS = 600_000_000_000L;
    /// The default hold of a report in a logged-on session's tail: 30 seconds.
    public static final long DEFAULT_REPORT_HOLD_NANOS = 30_000_000_000L;

    private static final long COUNT_MASK = (1L << 48) - 1;

    private final int shardCount;
    private final long clOrdIdRetentionNanos;
    private final long reportHoldNanos;
    /// For each shard, the highest log time of an entry applied.
    private final long[] shardTime;
    /// For each shard, the incarnation of the records applied: the number of the first record that
    /// was applied in each incarnation, in the order in which they followed one another.
    private final List<NavigableMap<Long, Long>> lineage = new ArrayList<>();
    private final NavigableMap<ProducerKey, Producer> producers = new TreeMap<>();
    private final NavigableMap<SessionKey, Session> sessions = new TreeMap<>();
    private final NavigableMap<UsedKey, Used> used = new TreeMap<>();
    /// For each shard, the used `ClOrdID`s of each order that is open.
    private final List<Map<Long, List<UsedKey>>> usedOfOpen = new ArrayList<>();
    /// For each shard, the used `ClOrdID`s of closed orders, in the order in which they closed.
    private final List<ArrayDeque<UsedKey>> closedUsed = new ArrayList<>();

    /// A producer in a shard.
    ///
    /// @param shard the shard
    /// @param producerId the producer
    public record ProducerKey(int shard, int producerId) implements Comparable<ProducerKey> {

        @Override
        public int compareTo(final ProducerKey other) {
            int byShard = Integer.compare(shard, other.shard);
            return byShard != 0 ? byShard : Integer.compare(producerId, other.producerId);
        }
    }

    /// A session in a shard.
    ///
    /// @param shard the shard
    /// @param senderCompId the session's `SenderCompID`
    public record SessionKey(int shard, String senderCompId) implements Comparable<SessionKey> {

        @Override
        public int compareTo(final SessionKey other) {
            int byShard = Integer.compare(shard, other.shard);
            return byShard != 0 ? byShard : senderCompId.compareTo(other.senderCompId);
        }
    }

    /// A used `ClOrdID`: of a new order, a replace or a cancel, applied or refused by the engine.
    ///
    /// @param senderCompId the session's `SenderCompID`
    /// @param clOrdId the `ClOrdID`
    /// @param shard the shard whose log holds the request
    /// @param orderId the order that the request made or named
    public record UsedKey(String senderCompId, String clOrdId, int shard, long orderId)
            implements Comparable<UsedKey> {

        private static final Comparator<UsedKey> ORDER = Comparator.comparing(UsedKey::senderCompId)
                .thenComparing(UsedKey::clOrdId).thenComparingInt(UsedKey::shard).thenComparingLong(UsedKey::orderId);

        @Override
        public int compareTo(final UsedKey other) {
            return ORDER.compare(this, other);
        }
    }

    /// What is kept of a producer in a shard.
    public static final class Producer {
        private long highestCount;
        private long fenceIncarnation;
        private long fenceRecord;
        private int fenceEpoch;
        private long lastEntryTime;

        Producer() {
        }

        /// The highest count (the low 48 bits) among the order ids of the producer's entries with a
        /// client block in the shard.
        ///
        /// @return the count, 0 if it has sent none
        public long highestCount() {
            return highestCount;
        }

        /// The incarnation of the producer's latest fence record in the shard.
        ///
        /// @return the incarnation, 0 if the shard's output has none
        public long fenceIncarnation() {
            return fenceIncarnation;
        }

        /// The number of the producer's latest fence record in the shard.
        ///
        /// @return the record number, 0 if the shard's output has none
        public long fenceRecord() {
            return fenceRecord;
        }

        /// The epoch that the producer's latest fence record gave it.
        ///
        /// @return the epoch, 0 if the shard's output has no fence record of the producer
        public int fenceEpoch() {
            return fenceEpoch;
        }

        /// The log time of the last entry in the shard of the producer's current epoch, its fence's
        /// entry not counted.
        ///
        /// @return the time, 0 if the epoch has none yet
        public long lastEntryTime() {
            return lastEntryTime;
        }

        void restore(final long count, final long incarnation, final long record, final int epoch,
                final long entryTime) {
            highestCount = count;
            fenceIncarnation = incarnation;
            fenceRecord = record;
            fenceEpoch = epoch;
            lastEntryTime = entryTime;
        }
    }

    /// A session's state in a shard, and its report tail there.
    public static final class Session {
        private boolean loggedOn;
        private int number;
        private int producerId;
        private int producerEpoch;
        private long sinceRecord;
        private long sinceTime;
        private final ArrayDeque<Report> tail = new ArrayDeque<>();

        Session() {
        }

        /// Whether the session is logged on in the shard.
        ///
        /// @return `true` if its last session entry there is a logon and no fence followed
        public boolean loggedOn() {
            return loggedOn;
        }

        /// The session's number in its gateway's commands, as its last logon entry gave it.
        ///
        /// @return the number, 0 if the shard has no logon entry of the session
        public int number() {
            return number;
        }

        /// The gateway that the session last logged on to.
        ///
        /// @return the producer id, 0 if none
        public int producerId() {
            return producerId;
        }

        /// That gateway's epoch at the logon.
        ///
        /// @return the epoch
        public int producerEpoch() {
            return producerEpoch;
        }

        /// The number of the record since which the session is logged on or off.
        ///
        /// @return the record number, 0 if the shard has no session entry of it
        public long sinceRecord() {
            return sinceRecord;
        }

        /// The log time of that record.
        ///
        /// @return the time
        public long sinceTime() {
            return sinceTime;
        }

        /// The session's report tail, oldest first.
        ///
        /// @return the reports
        public List<Report> tail() {
            return List.copyOf(tail);
        }

        void restore(final boolean on, final int sessionNumber, final int producer, final int epoch,
                final long record, final long time) {
            loggedOn = on;
            number = sessionNumber;
            producerId = producer;
            producerEpoch = epoch;
            sinceRecord = record;
            sinceTime = time;
        }

        void restore(final Report report) {
            tail.add(report);
        }
    }

    /// A used `ClOrdID`'s value.
    public static final class Used {
        private final int producerId;
        private boolean closed;
        private long closedAt;

        Used(final int producerIdArg) {
            this.producerId = producerIdArg;
        }

        /// The gateway that sent the request.
        ///
        /// @return the producer id
        public int producerId() {
            return producerId;
        }

        /// Whether the request's order has closed.
        ///
        /// @return `true` once the order's record has ended
        public boolean closed() {
            return closed;
        }

        /// The shard's log time when the order closed.
        ///
        /// @return the time, 0 while the order is open
        public long closedAt() {
            return closedAt;
        }

        void restore(final boolean wasClosed, final long time) {
            closed = wasClosed;
            closedAt = time;
        }
    }

    /// An order's record right after a report: what a gateway needs to send the report again as it
    /// was.
    public static final class After {
        private final long openQuantity;
        private final long doneQuantity;
        private final long fillValue;
        private final String clOrdId;
        private final String previousClOrdId;
        private final byte[] block;

        /// Creates the snapshot.
        ///
        /// @param openQuantityArg the order's open quantity
        /// @param doneQuantityArg its done quantity
        /// @param fillValueArg the value of its fills: the sum of price times quantity
        /// @param clOrdIdArg its `ClOrdID`
        /// @param previousClOrdIdArg its previous `ClOrdID`, empty if it was never replaced
        /// @param blockArg the client block in force; kept, not copied
        After(final long openQuantityArg, final long doneQuantityArg, final long fillValueArg,
                final String clOrdIdArg, final String previousClOrdIdArg, final byte[] blockArg) {
            this.openQuantity = openQuantityArg;
            this.doneQuantity = doneQuantityArg;
            this.fillValue = fillValueArg;
            this.clOrdId = clOrdIdArg;
            this.previousClOrdId = previousClOrdIdArg;
            this.block = blockArg;
        }

        /// The snapshot of a record as it is now.
        ///
        /// @param record the order's record
        /// @return the snapshot
        static After of(final OrderRecord record) {
            return new After(record.openQuantity(), record.doneQuantity(), record.fillValue(), record.clOrdId(),
                    record.previousClOrdId(), record.blockBytes());
        }

        /// The order's open quantity right after the report.
        ///
        /// @return the quantity
        public long openQuantity() {
            return openQuantity;
        }

        /// The order's done quantity right after the report.
        ///
        /// @return the quantity
        public long doneQuantity() {
            return doneQuantity;
        }

        /// The value of the order's fills right after the report: the sum of price times quantity.
        ///
        /// @return the value
        public long fillValue() {
            return fillValue;
        }

        /// The order's `ClOrdID` right after the report. For the engine's refusal of a cancel or a
        /// replace, it is the reply's `OrigClOrdID`.
        ///
        /// @return the `ClOrdID`
        public String clOrdId() {
            return clOrdId;
        }

        /// The order's previous `ClOrdID` right after the report (FIX's `OrigClOrdID`).
        ///
        /// @return the `ClOrdID`, empty if the order was never replaced
        public String previousClOrdId() {
            return previousClOrdId;
        }

        /// The client block that was in force right after the report.
        ///
        /// @return a copy of its bytes
        public byte[] block() {
            return block.clone();
        }

        byte[] blockBytes() {
            return block;
        }
    }

    /// One report of a session's tail: the output record, and the order right after it.
    public static final class Report {
        private final long recordNumber;
        private final long incarnation;
        private final long time;
        private final byte[] record;
        private final After after;

        /// Creates a report.
        ///
        /// @param recordNumberArg the output record's number
        /// @param incarnationArg its incarnation
        /// @param timeArg the log time of its entry
        /// @param recordArg the output record, header included; kept, not copied
        /// @param afterArg the order's record right after the report
        Report(final long recordNumberArg, final long incarnationArg, final long timeArg, final byte[] recordArg,
                final After afterArg) {
            this.recordNumber = recordNumberArg;
            this.incarnation = incarnationArg;
            this.time = timeArg;
            this.record = recordArg;
            this.after = afterArg;
        }

        /// The output record's number.
        ///
        /// @return the record number
        public long recordNumber() {
            return recordNumber;
        }

        /// The output record's incarnation.
        ///
        /// @return the incarnation
        public long incarnation() {
            return incarnation;
        }

        /// The log time of the record's entry.
        ///
        /// @return the time
        public long time() {
            return time;
        }

        /// The output record, header included.
        ///
        /// @return a copy of its bytes
        public byte[] record() {
            return record.clone();
        }

        /// The order's record right after the report.
        ///
        /// @return the snapshot
        public After after() {
            return after;
        }

        byte[] recordBytes() {
            return record;
        }
    }

    /// Creates an empty state.
    ///
    /// @param shardCountArg how many shards the replica reads
    /// @param clOrdIdRetentionNanosArg how long a used `ClOrdID` is kept after its order closed
    /// @param reportHoldNanosArg how long a report is held in a logged-on session's tail
    public ReadBackState(final int shardCountArg, final long clOrdIdRetentionNanosArg,
            final long reportHoldNanosArg) {
        this.shardCount = shardCountArg;
        this.clOrdIdRetentionNanos = clOrdIdRetentionNanosArg;
        this.reportHoldNanos = reportHoldNanosArg;
        this.shardTime = new long[shardCountArg];
        for (int shard = 0; shard < shardCountArg; shard++) {
            lineage.add(new TreeMap<>());
            usedOfOpen.add(new HashMap<>());
            closedUsed.add(new ArrayDeque<>());
        }
    }

    /// The retention of a used `ClOrdID`. It is part of the state: a checkpoint holds it.
    ///
    /// @return the retention in nanoseconds of log time
    public long clOrdIdRetentionNanos() {
        return clOrdIdRetentionNanos;
    }

    /// The hold of a report in a logged-on session's tail. It is part of the state.
    ///
    /// @return the hold in nanoseconds of log time
    public long reportHoldNanos() {
        return reportHoldNanos;
    }

    /// A record of a shard was applied: its incarnation is that of the shard's records from it on,
    /// until a record of another one.
    ///
    /// @param shard the shard
    /// @param recordNumber the record's number
    /// @param incarnation the record's incarnation
    void applied(final int shard, final long recordNumber, final long incarnation) {
        NavigableMap<Long, Long> incarnations = lineage.get(shard);
        Map.Entry<Long, Long> last = incarnations.lastEntry();
        if (last == null || last.getValue() != incarnation) {
            incarnations.put(recordNumber, incarnation);
        }
    }

    /// The incarnation in which this state applied a record of a shard. A gateway's place is in
    /// this state's own history only if its record has this incarnation here: a state that reads
    /// a stretch of a restored log that was abandoned holds other records under the same numbers.
    ///
    /// @param shard the shard
    /// @param recordNumber a record number, at or below the shard's place
    /// @return the incarnation, or 0 if the state applied no record at or before that number
    public long incarnationAt(final int shard, final long recordNumber) {
        Map.Entry<Long, Long> from = lineage.get(shard).floorEntry(recordNumber);
        return from == null ? 0L : from.getValue();
    }

    /// The incarnations of a shard's applied records: the first record applied in each.
    ///
    /// @param shard the shard
    /// @return the first record's number and the incarnation, in order
    public NavigableMap<Long, Long> lineage(final int shard) {
        return Collections.unmodifiableNavigableMap(lineage.get(shard));
    }

    void restoreLineage(final int shard, final long firstRecord, final long incarnation) {
        lineage.get(shard).put(firstRecord, incarnation);
    }

    /// An entry of a producer was applied in a shard: the shard's time and the producer's last
    /// entry time move up, and the used `ClOrdID`s whose retention has passed are dropped. Not
    /// called for a fence's entry, which is the successor's ([#fence]).
    ///
    /// @param shard the shard
    /// @param producerId the entry's producer
    /// @param time the entry's log time
    void entry(final int shard, final int producerId, final long time) {
        Producer producer = producer(shard, producerId);
        producer.lastEntryTime = Math.max(producer.lastEntryTime, time);
        time(shard, time);
    }

    private void time(final int shard, final long time) {
        if (time <= shardTime[shard]) {
            return;
        }
        shardTime[shard] = time;
        ArrayDeque<UsedKey> closed = closedUsed.get(shard);
        while (!closed.isEmpty()) {
            Used value = used.get(closed.peekFirst());
            if (value != null && time - value.closedAt <= clOrdIdRetentionNanos) {
                break;
            }
            used.remove(closed.pollFirst());
        }
    }

    /// An entry with a client block: its order id's count is the producer's highest, if it is.
    ///
    /// @param shard the shard
    /// @param producerId the entry's producer
    /// @param orderId the block's order id
    void count(final int shard, final int producerId, final long orderId) {
        Producer producer = producer(shard, producerId);
        producer.highestCount = Math.max(producer.highestCount, orderId & COUNT_MASK);
    }

    /// A fence record: the producer was given an epoch. Every session of the producer in the shard
    /// is logged off, with its tail as the old gateway's last entry left it.
    ///
    /// @param shard the shard
    /// @param producerId the producer
    /// @param epoch the epoch that it was given
    /// @param incarnation the fence record's incarnation
    /// @param recordNumber the fence record's number
    /// @param time the log time of the fence's entry
    void fence(final int shard, final int producerId, final int epoch, final long incarnation,
            final long recordNumber, final long time) {
        for (final Map.Entry<SessionKey, Session> entry : ofShard(shard).entrySet()) {
            Session session = entry.getValue();
            if (session.loggedOn && session.producerId == producerId) {
                logOff(entry.getKey(), session, recordNumber, time);
            }
        }
        Producer producer = producer(shard, producerId);
        producer.fenceEpoch = epoch;
        producer.fenceIncarnation = incarnation;
        producer.fenceRecord = recordNumber;
        // The last entry time is the epoch's: the new one has no entry yet. The fence's own entry is
        // not counted, and neither is any entry of the old gateway, so that a session which the
        // successor logs on at an earlier log time (a log's time can go back) loses no report by them.
        producer.lastEntryTime = 0L;
        time(shard, time);
    }

    /// A session's logon entry.
    ///
    /// @param shard the shard
    /// @param senderCompId the session's `SenderCompID`
    /// @param number the session's number in its gateway's commands
    /// @param producerId the gateway
    /// @param producerEpoch its epoch
    /// @param recordNumber the entry's output record
    /// @param time the entry's log time
    void logon(final int shard, final String senderCompId, final int number, final int producerId,
            final int producerEpoch, final long recordNumber, final long time) {
        SessionKey key = new SessionKey(shard, senderCompId);
        Session session = sessions.computeIfAbsent(key, k -> new Session());
        trim(key, session);
        session.restore(true, number, producerId, producerEpoch, recordNumber, time);
    }

    /// A session's logoff entry. One that names another gateway or another number than the
    /// session's last logon (a displaced connection's) changes nothing.
    ///
    /// @param shard the shard
    /// @param senderCompId the session's `SenderCompID`
    /// @param number the session's number in its gateway's commands
    /// @param producerId the gateway
    /// @param recordNumber the entry's output record
    /// @param time the entry's log time
    void logoff(final int shard, final String senderCompId, final int number, final int producerId,
            final long recordNumber, final long time) {
        SessionKey key = new SessionKey(shard, senderCompId);
        Session session = sessions.get(key);
        if (session != null && session.loggedOn && session.number == number && session.producerId == producerId) {
            logOff(key, session, recordNumber, time);
        }
    }

    private void logOff(final SessionKey key, final Session session, final long recordNumber, final long time) {
        trim(key, session);
        session.loggedOn = false;
        session.sinceRecord = recordNumber;
        session.sinceTime = time;
    }

    /// A request's `ClOrdID` is used, by a request for an order that is open.
    ///
    /// @param shard the shard whose log holds the request
    /// @param senderCompId the session's `SenderCompID`
    /// @param clOrdId the `ClOrdID`
    /// @param orderId the order that the request made or named
    /// @param producerId the gateway that sent the request
    void used(final int shard, final String senderCompId, final String clOrdId, final long orderId,
            final int producerId) {
        UsedKey key = new UsedKey(senderCompId, clOrdId, shard, orderId);
        if (used.containsKey(key)) {
            return;
        }
        used.put(key, new Used(producerId));
        usedOfOpen.get(shard).computeIfAbsent(orderId, id -> new ArrayList<>(2)).add(key);
    }

    /// A request's `ClOrdID` is used, by a request that names an order with no open record (a
    /// replace that lost the race against its order's last fill): it is kept as of a closed order,
    /// for the retention from the shard's time now. Nothing would close it later.
    ///
    /// @param shard the shard whose log holds the request
    /// @param senderCompId the session's `SenderCompID`
    /// @param clOrdId the `ClOrdID`
    /// @param orderId the order that the request named
    /// @param producerId the gateway that sent the request
    void usedOfClosed(final int shard, final String senderCompId, final String clOrdId, final long orderId,
            final int producerId) {
        UsedKey key = new UsedKey(senderCompId, clOrdId, shard, orderId);
        if (used.containsKey(key)) {
            return;
        }
        Used value = new Used(producerId);
        value.restore(true, shardTime[shard]);
        used.put(key, value);
        closedUsed.get(shard).add(key);
    }

    /// An order's record ended: its used `ClOrdID`s are kept for the retention from now, in the
    /// shard's log time.
    ///
    /// @param shard the shard
    /// @param orderId the order
    void closed(final int shard, final long orderId) {
        List<UsedKey> keys = usedOfOpen.get(shard).remove(orderId);
        if (keys == null) {
            return;
        }
        Collections.sort(keys);
        for (final UsedKey key : keys) {
            Used value = used.get(key);
            if (value != null) {
                value.closed = true;
                value.closedAt = shardTime[shard];
                closedUsed.get(shard).add(key);
            }
        }
    }

    /// A report of a session's order: added to the session's tail in the shard.
    ///
    /// @param shard the shard
    /// @param senderCompId the session's `SenderCompID`
    /// @param report the report
    void report(final int shard, final String senderCompId, final Report report) {
        SessionKey key = new SessionKey(shard, senderCompId);
        Session session = sessions.computeIfAbsent(key, k -> new Session());
        trim(key, session);
        session.tail.add(report);
    }

    /// A shard's day end: what a logged-off session's tail holds of that shard is dropped, as the
    /// daily reset removes a session's stored messages.
    ///
    /// @param shard the shard
    void dayEnd(final int shard) {
        for (final Session session : ofShard(shard).values()) {
            if (!session.loggedOn) {
                session.tail.clear();
            }
        }
    }

    /// Applies the tail's rule to every tail: the state's settled form, which a checkpoint writes
    /// and an answer to a gateway is made from.
    public void settle() {
        for (final Map.Entry<SessionKey, Session> entry : sessions.entrySet()) {
            trim(entry.getKey(), entry.getValue());
        }
    }

    private void trim(final SessionKey key, final Session session) {
        if (!session.loggedOn) {
            return;
        }
        Producer producer = producers.get(new ProducerKey(key.shard(), session.producerId));
        if (producer == null) {
            return;
        }
        long last = producer.lastEntryTime;
        while (!session.tail.isEmpty()
                && last - Math.max(session.tail.peekFirst().time, session.sinceTime) > reportHoldNanos) {
            session.tail.pollFirst();
        }
    }

    private Producer producer(final int shard, final int producerId) {
        return producers.computeIfAbsent(new ProducerKey(shard, producerId), key -> new Producer());
    }

    private NavigableMap<SessionKey, Session> ofShard(final int shard) {
        return sessions.subMap(new SessionKey(shard, ""), true, new SessionKey(shard + 1, ""), false);
    }

    /// The highest log time of an entry applied in a shard.
    ///
    /// @param shard the shard
    /// @return the time, 0 if none was applied
    public long shardTime(final int shard) {
        return shardTime[shard];
    }

    /// How many shards the state has.
    ///
    /// @return the shard count
    public int shardCount() {
        return shardCount;
    }

    /// What is kept of a producer in a shard.
    ///
    /// @param shard the shard
    /// @param producerId the producer
    /// @return the producer, or `null` if the shard's output has nothing of it
    public @Nullable Producer producerOf(final int shard, final int producerId) {
        return producers.get(new ProducerKey(shard, producerId));
    }

    /// Every producer, by shard and id.
    ///
    /// @return the producers
    public NavigableMap<ProducerKey, Producer> producers() {
        return Collections.unmodifiableNavigableMap(producers);
    }

    /// A session's state in a shard.
    ///
    /// @param shard the shard
    /// @param senderCompId the session's `SenderCompID`
    /// @return the session, or `null` if the shard's output has nothing of it
    public @Nullable Session session(final int shard, final String senderCompId) {
        return sessions.get(new SessionKey(shard, senderCompId));
    }

    /// Every session, by shard and `SenderCompID`.
    ///
    /// @return the sessions
    public NavigableMap<SessionKey, Session> sessions() {
        return Collections.unmodifiableNavigableMap(sessions);
    }

    /// Every used `ClOrdID`.
    ///
    /// @return the used `ClOrdID`s, in the order of their keys
    public NavigableMap<UsedKey, Used> used() {
        return Collections.unmodifiableNavigableMap(used);
    }

    void restoreTime(final int shard, final long time) {
        shardTime[shard] = time;
    }

    Producer restoreProducer(final ProducerKey key) {
        return producers.computeIfAbsent(key, k -> new Producer());
    }

    Session restoreSession(final SessionKey key) {
        return sessions.computeIfAbsent(key, k -> new Session());
    }

    void restoreUsed(final UsedKey key, final int producerId, final boolean wasClosed, final long closedAt) {
        Used value = new Used(producerId);
        value.restore(wasClosed, closedAt);
        used.put(key, value);
        if (!wasClosed) {
            usedOfOpen.get(key.shard()).computeIfAbsent(key.orderId(), id -> new ArrayList<>(2)).add(key);
        }
    }

    /// After every used `ClOrdID` was restored: puts the closed ones in the order in which their
    /// retention ends.
    void restored() {
        List<UsedKey> closed = new ArrayList<>();
        for (final Map.Entry<UsedKey, Used> entry : used.entrySet()) {
            if (entry.getValue().closed) {
                closed.add(entry.getKey());
            }
        }
        closed.sort(Comparator.comparingLong((UsedKey key) -> closedAt(key)).thenComparing(Comparator.naturalOrder()));
        for (final UsedKey key : closed) {
            closedUsed.get(key.shard()).add(key);
        }
    }

    private long closedAt(final UsedKey key) {
        Used value = used.get(key);
        return value == null ? 0L : value.closedAt;
    }
}
