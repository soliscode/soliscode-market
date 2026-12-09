/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.cluster;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.eventfeed.EventId;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.eventfeed.StatefulProjection;
import com.soliscode.market.eventfeed.source.FeedSource;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.transport.chronicle.BookChangedLogRecord;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

/// T-0524 (ADR 063, section 4): a matching cluster's output as the feed reads it: every shard's output recording,
/// read by one [OutputFollower] that the feed thread drives, and given to the feed as two sources: the shards'
/// events ([#events], for `instrument-status`, `kill-switch`, `trade-stats` and `trades`) and the books their
/// market data makes ([#books], for `book`).
///
/// - **One start for every shard.** The two sources open together and get the same answer: resumed from the
///   places saved with the checkpoint (this object's state), or a cold start of every shard from its first record
///   kept. The shard sources share their projections, and a projection's reset clears its whole entity, so a cold
///   start of one shard is a cold start of all (a checkpoint without places, a shard whose saved place is of
///   another log, or a fork listed in `market.output.resume-after-fork`, whose lost end the state tables would
///   keep).
/// - **Places.** A shard's place moves on only over records that both sources have given to their projections,
///   so the checkpoint never covers a record that a projection has not seen.
/// - **Stops.** A shard whose followers all start after its place (R8), or whose place is past a fork the operator
///   has not listed (R4), stops being read, and the error is logged; the other shards are read on.
/// - **RFQ's place** (T-0617, ADR 067 section 8): where the feed also reads RFQ's output ([RfqFeedSource], given by
///   [#rfq]), its place is saved in this state too, under `15:<first incarnation hex>`; it is RFQ's own, and a
///   cold start of the shards leaves it as it is.
///
/// Thread safety: the feed thread only.
public final class ClusterOutput implements StatefulProjection, EventId.Current {

    /// The events source's name.
    public static final String EVENTS = "output-events";
    /// The books source's name.
    public static final String BOOKS = "output-books";
    /// The state's key in the checkpoint.
    public static final String STATE_KEY = "output-places";

    private static final Logger LOG = LoggerFactory.getLogger(ClusterOutput.class);
    /// How many records may wait for either source before the follower is read again.
    private static final int MAX_WAITING = 4096;
    private static final int STATE_FORMAT = 2;

    private final OutputFollower.Settings settings;
    private final OutputFollower.ForkList resumeAfterFork;
    private final View<MatchingEvent> events;
    private final View<BookChangedLogRecord> books;
    private final Map<String, Place> saved = new HashMap<>();
    private final Map<Integer, ArrayDeque<Entry>> unsettled = new HashMap<>();
    private final Map<Integer, String> reported = new HashMap<>();
    private final BookDepths depths = new BookDepths();
    private final SbeCodec codec = new SbeCodec();
    private final ByteBuffer decodeBuffer = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
    private long undecodable;
    private @Nullable OutputFollower follower;
    private OpenResult decision = OpenResult.COLD_START;
    private boolean cold;
    private EventId current = EventId.ofQueue(EventId.QUEUE_MATCHING, 0L);
    private @Nullable RfqFeedSource rfq;

    /// Creates the output; nothing is read until a source opens.
    ///
    /// @param settingsArg where the follower reads from
    /// @param resumeAfterForkArg the forks the operator listed
    public ClusterOutput(final OutputFollower.Settings settingsArg, final OutputFollower.ForkList resumeAfterForkArg) {
        this.settings = settingsArg;
        this.resumeAfterFork = resumeAfterForkArg;
        this.events = new View<>(EVENTS);
        this.books = new View<>(BOOKS);
    }

    /// T-0617 (ADR 067, section 8): the feed's reader of RFQ's output, whose place this state holds beside the
    /// shards'. Set before the feed's runtime is built, so that the checkpoint's place reaches it.
    ///
    /// @param source the RFQ source
    /// @return this output
    public ClusterOutput rfq(final RfqFeedSource source) {
        this.rfq = source;
        return this;
    }

    /// The shards' events.
    ///
    /// @return the source
    public FeedSource<MatchingEvent> events() {
        return events;
    }

    /// The shards' books.
    ///
    /// @return the source
    public FeedSource<BookChangedLogRecord> books() {
        return books;
    }

    @Override
    public EventId of(final long srcSeq) {
        return current;
    }

    // ---- opening, and the cold start of every shard

    private OpenResult open() {
        if (follower == null) {
            start();
        }
        return decision;
    }

    private void start() {
        boolean resumed = !cold && placeForEveryShard(saved.keySet(), settings.shards().size());
        if (!resumed) {
            saved.clear();
            depths.clear();
        }
        decision = resumed ? OpenResult.RESUMED : cold ? OpenResult.GAP : OpenResult.COLD_START;
        cold = false;
        OutputFollower.Rules rules = new OutputFollower.Rules(this::startPlace, true, resumeAfterFork);
        OutputFollower started = new OutputFollower(settings, rules, new Handler(), "event-feed-output");
        started.startPolled();
        follower = started;
        LOG.info("Event feed: reading {} shards' output ({})", settings.shards().size(), decision);
    }

    /// Whether the saved places name every shard: a shard with none would be read from its first record into
    /// projections restored from the others' places, and counted twice (Codex's review of T-0524).
    ///
    /// @param keys the saved places' keys, `<shard>:<first incarnation hex>`
    /// @param shards how many shards
    /// @return whether each shard has one
    static boolean placeForEveryShard(final java.util.Set<String> keys, final int shards) {
        for (int shard = 0; shard < shards; shard++) {
            String prefix = shard + ":";
            if (keys.stream().noneMatch(k -> k.startsWith(prefix))) {
                return false;
            }
        }
        return true;
    }

    /// The place a shard's reader starts after in its log; a saved place of another log makes every shard start
    /// again, cold.
    private @Nullable Place startPlace(final int shard, final long firstIncarnation) {
        Place place = saved.get(key(shard, firstIncarnation));
        if (place == null && saved.keySet().stream().anyMatch(k -> k.startsWith(shard + ":"))) {
            LOG.warn("Event feed: shard {} is a new log (first incarnation {}); every shard starts again from its "
                    + "first record kept", shard, Long.toHexString(firstIncarnation));
            cold = true;
        }
        return place;
    }

    /// Closes the follower and forgets what was read: both sources open again, as a gap.
    private void startAgainCold() {
        OutputFollower open = follower;
        follower = null;
        if (open != null) {
            open.close();
        }
        unsettled.clear();
        events.waiting.clear();
        books.waiting.clear();
        events.open = false;
        books.open = false;
        cold = true;
    }

    private static String key(final int shard, final long firstIncarnation) {
        return shard + ":" + Long.toHexString(firstIncarnation);
    }

    // ---- reading

    /// Reads the follower while both sources have room.
    private void fill() {
        OutputFollower open = follower;
        if (open == null || full()) {
            return;
        }
        open.poll();
        if (cold) {
            startAgainCold();
            return;
        }
        reportFailures(open);
    }

    private boolean full() {
        return events.waiting.size() >= MAX_WAITING || books.waiting.size() >= MAX_WAITING;
    }

    /// Logs each shard whose reader stopped, once for each error.
    private void reportFailures(final OutputFollower open) {
        for (int shard = 0; shard < settings.shards().size(); shard++) {
            String failure = open.failure(shard);
            if (failure != null && !failure.equals(reported.put(shard, failure))) {
                LOG.error("Event feed: shard {} is no longer read: {}. Clear the feed's checkpoint, or list the fork "
                        + "in market.output.resume-after-fork, and start the feed again", shard, failure);
            }
        }
    }

    /// One output record, as the follower gives it: queued for the source that takes it, if any.
    private void onRecord(final int shard, final Place place, final DirectBuffer buffer, final int offset,
            final int length) {
        Entry entry = new Entry(shard, place);
        unsettled.computeIfAbsent(shard, s -> new ArrayDeque<>()).addLast(entry);
        int kind = ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET));
        if (kind == ClusterProtocol.OUT_EVENT) {
            byte[] body = new byte[length - ClusterProtocol.OUT_BODY_OFFSET];
            buffer.getBytes(offset + ClusterProtocol.OUT_BODY_OFFSET, body);
            entry.event = body;
            events.waiting.addLast(entry);
        } else if (kind == ClusterProtocol.OUT_MD) {
            int at = offset + ClusterProtocol.OUT_MD_BODY_OFFSET;
            byte[] body = new byte[offset + length - at];
            buffer.getBytes(at, body);
            try {
                entry.book = depths.apply(body);
            } catch (final RuntimeException e) {
                undecodable++;
                if (undecodable == 1) {
                    LOG.warn("Event feed: shard {}'s market-data record {} is not of the venue's encoding; such "
                            + "records are passed over: {}", shard, place.recordNumber(), e.toString());
                }
            }
            if (entry.book != null) {
                books.waiting.addLast(entry);
            } else {
                entry.given = true;
            }
        } else {
            entry.given = true;
        }
        settle(shard);
    }

    /// Moves a shard's saved place over the records at the front that every source has given.
    private void settle(final int shard) {
        ArrayDeque<Entry> queue = unsettled.get(shard);
        if (queue == null) {
            return;
        }
        while (!queue.isEmpty() && queue.peekFirst().given) {
            Place place = queue.pollFirst().place;
            saved.put(key(shard, place.firstIncarnation()), place);
        }
    }

    // ---- the checkpoint's state

    @Override
    public String stateKey() {
        return STATE_KEY;
    }

    @Override
    public byte[] saveState() {
        Map<String, Place> places = new HashMap<>(saved);
        RfqFeedSource rfqSource = rfq;
        if (rfqSource != null) {
            rfqSource.placeInto(places);
        }
        StateCodec out = StateCodec.writer();
        putPlaces(out, places);
        depths.save(out);
        return out.toByteArray();
    }

    @Override
    public void restoreState(final byte[] state) {
        StateCodec in = StateCodec.reader(state);
        saved.clear();
        Map<String, Place> places = getPlaces(in);
        RfqFeedSource rfqSource = rfq;
        if (rfqSource != null) {
            rfqSource.restorePlace(places);
        }
        places.keySet().removeIf(RfqFeedSource::isRfqKey);
        saved.putAll(places);
        depths.restore(in);
    }

    /// Writes the places part of this state: its format, then each place by its key.
    ///
    /// @param out the state
    /// @param places the places, by `<shard>:<first incarnation hex>`
    static void putPlaces(final StateCodec out, final Map<String, Place> places) {
        out.putInt(STATE_FORMAT).putInt(places.size());
        for (final Map.Entry<String, Place> entry : places.entrySet()) {
            Place p = entry.getValue();
            out.putString(entry.getKey()).putLong(p.firstIncarnation()).putLong(p.incarnation()).putInt(p.shard())
                    .putLong(p.commandNumber())
                    .putInt(p.count()).putLong(p.recordNumber()).putLong(p.logPosition());
        }
    }

    /// Reads the places part of this state.
    ///
    /// @param in the state
    /// @return the places, by key
    /// @throws IllegalStateException if the state is of another format
    static Map<String, Place> getPlaces(final StateCodec in) {
        if (in.getInt() != STATE_FORMAT) {
            throw new IllegalStateException("the checkpoint's output places are of another format");
        }
        Map<String, Place> places = new HashMap<>();
        int count = in.getInt();
        for (int i = 0; i < count; i++) {
            // The key is the reader's shard and the log; a record's own shard is its header's.
            String key = in.getString();
            Place place = new Place(in.getLong(), in.getLong(), in.getInt(), in.getLong(), in.getInt(), in.getLong(),
                    in.getLong());
            places.put(key, place);
        }
        return places;
    }

    /// One output record that a source may still have to give.
    private static final class Entry {
        private final int shard;
        private final Place place;
        private byte @Nullable [] event;
        private @Nullable BookChangedLogRecord book;
        private boolean given;

        private Entry(final int shardArg, final Place placeArg) {
            this.shard = shardArg;
            this.place = placeArg;
        }
    }

    /// Receives the follower's records, on the feed thread (the follower is polled).
    private final class Handler implements OutputFollower.Handler {

        @Override
        public void onRecord(final int shard, final Place place, final DirectBuffer buffer, final int offset,
                final int length) {
            ClusterOutput.this.onRecord(shard, place, buffer, offset, length);
        }

        @Override
        public void startedAt(final int shard, final long firstRecordNumber) {
            LOG.info("Event feed: shard {} read from its first record kept, record {}", shard, firstRecordNumber);
        }

        @Override
        public void tookUpAtFork(final int shard, final Place had, final Place fork, final long boundary) {
            LOG.warn("Event feed: shard {}'s place (record {}) is past the restore boundary {} of the fork to {}, "
                    + "listed in market.output.resume-after-fork: every shard starts again from its first record kept",
                    shard, had.recordNumber(), boundary, Long.toHexString(fork.incarnation()));
            cold = true;
        }
    }

    /// One of the two sources over the output.
    private final class View<R> implements FeedSource<R> {
        private final String name;
        private final ArrayDeque<Entry> waiting = new ArrayDeque<>();
        private boolean open;
        private long given;

        private View(final String nameArg) {
            this.name = nameArg;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public OpenResult tryOpen(final long resumeAfter) {
            if (open) {
                throw new IllegalStateException("source " + name + " is already open");
            }
            OpenResult result = open();
            open = true;
            return result;
        }

        @Override
        @SuppressWarnings("unchecked")
        public boolean poll(final RecordHandler<R> handler) {
            if (!open) {
                return false;
            }
            if (waiting.isEmpty()) {
                fill();
            }
            Entry entry = waiting.pollFirst();
            if (entry == null) {
                return false;
            }
            current = EventId.ofOutput(entry.place.incarnation(), entry.shard, entry.place.commandNumber(),
                    entry.place.count());
            byte[] body = entry.event;
            R record;
            if (body != null) {
                decodeBuffer.clear();
                decodeBuffer.put(body).flip();
                record = (R) codec.decode(decodeBuffer, 0);
            } else {
                record = (R) entry.book;
            }
            given++;
            try {
                if (record != null) {
                    handler.onRecord(record, entry.place.recordNumber());
                }
            } finally {
                entry.given = true;
                settle(entry.shard);
            }
            return true;
        }

        @Override
        public long position() {
            return open ? given : NO_POSITION;
        }

        @Override
        public long lag() {
            return waiting.size();
        }

        @Override
        public void close() {
            OutputFollower open1 = follower;
            follower = null;
            if (open1 != null) {
                open1.close();
            }
            open = false;
        }
    }
}
