/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.cluster;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.eventfeed.EventId;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.eventfeed.StatefulProjection;
import com.soliscode.market.eventfeed.source.FeedSource;
import com.soliscode.market.eventfeed.source.OpenResult;

/// T-0617 (ADR 067, section 8): RFQ's recorded output as a source of the feed, `shard-15`, in both of the feed's
/// runtimes: read by an [RfqOutput] of its own, polled by the feed's thread.
///
/// - **Its place** is the last record given to its projections, saved with the checkpoint in the `output-places`
///   state under `15:<first incarnation hex>` (in the cluster runtime by [ClusterOutput], which holds the shards'
///   places in the same state; in Topology B's runtime by this source itself), so it is saved only once the sink
///   has made durable what was emitted before it (ADR 037, section 4).
/// - **Its start.** With a place, it reads from it by ADR 063's rules: a place of another log (new cluster
///   directories), or past a fork listed in `market.output.resume-after-fork`, starts RFQ again from its first
///   record, as a gap; a place past a fork not listed, or one every member starts after, stops the reader, and the
///   error is logged. Without a place, it is a cold start from the first record. A cold start or a gap resets RFQ's
///   part of `trade-stats` only: it is independent of the matching sources' starts. The feed takes only RFQ's
///   trades, never a context record, so a place needs no context pass ([RfqOutput#contextUpTo]).
/// - **Identity.** Each record's `eventId` is its output identity, shard 15 ([#of]).
///
/// Thread safety: the feed thread only.
public final class RfqFeedSource implements FeedSource<RfqEvent>, EventId.Current, StatefulProjection {

    /// The source's name.
    public static final String NAME = "shard-" + RfqProtocol.SHARD;

    private static final Logger LOG = LoggerFactory.getLogger(RfqFeedSource.class);
    private static final String KEY_PREFIX = RfqProtocol.SHARD + ":";

    private final Readers readers;
    private final OutputFollower.ForkList resumeAfterFork;
    private final ArrayDeque<Entry> waiting = new ArrayDeque<>();
    private @Nullable Reader reader;
    private @Nullable Place saved;
    private @Nullable String reported;
    private boolean open;
    private boolean cold;
    private EventId current = EventId.ofOutput(0L, RfqProtocol.SHARD, 0L, 0);

    /// Creates the source; nothing is read until it opens.
    ///
    /// @param readersArg opens the reader of RFQ's output
    /// @param resumeAfterForkArg the forks the operator listed (`market.output.resume-after-fork`)
    public RfqFeedSource(final Readers readersArg, final OutputFollower.ForkList resumeAfterForkArg) {
        this.readers = readersArg;
        this.resumeAfterFork = resumeAfterForkArg;
    }

    /// The readers of RFQ's cluster.
    ///
    /// @param settings RFQ's cluster and the feed's endpoints
    /// @return readers that start an [RfqOutput], polled
    public static Readers readersOf(final OutputFollower.Settings settings) {
        return (rules, handler) -> {
            RfqOutput output = new RfqOutput(settings, rules, handler, "event-feed-rfq");
            output.startPolled();
            return new Reader() {
                @Override
                public int poll() {
                    return output.poll();
                }

                @Override
                public @Nullable String failure() {
                    return output.failure();
                }

                @Override
                public void close() {
                    output.close();
                }
            };
        };
    }

    /// Whether a key of the `output-places` state is RFQ's.
    ///
    /// @param key the key, `<shard>:<first incarnation hex>`
    /// @return whether its shard is RFQ's
    public static boolean isRfqKey(final String key) {
        return key.startsWith(KEY_PREFIX);
    }

    /// Puts this source's place, if any, among the `output-places` state's.
    ///
    /// @param places the state's places, by key
    void placeInto(final Map<String, Place> places) {
        Place place = saved;
        if (place != null) {
            places.put(KEY_PREFIX + Long.toHexString(place.firstIncarnation()), place);
        }
    }

    /// Takes this source's place from the `output-places` state's, none if it has none.
    ///
    /// @param places the state's places, by key
    void restorePlace(final Map<String, Place> places) {
        saved = null;
        for (final Map.Entry<String, Place> entry : places.entrySet()) {
            if (isRfqKey(entry.getKey())) {
                saved = entry.getValue();
            }
        }
    }

    /// The place of the last record given to the projections.
    ///
    /// @return the place, or `null`
    @Nullable Place place() {
        return saved;
    }

    @Override
    public EventId of(final long srcSeq) {
        return current;
    }

    // ---- the source

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public OpenResult tryOpen(final long resumeAfter) {
        if (open) {
            throw new IllegalStateException("source " + NAME + " is already open");
        }
        OpenResult result = cold ? OpenResult.GAP : saved != null ? OpenResult.RESUMED : OpenResult.COLD_START;
        if (result != OpenResult.RESUMED) {
            saved = null;
        }
        cold = false;
        reader = readers.open(new OutputFollower.Rules(this::startPlace, true, resumeAfterFork), new Handler());
        open = true;
        LOG.info("Event feed: reading RFQ's output ({})", result);
        return result;
    }

    @Override
    public boolean poll(final RecordHandler<RfqEvent> handler) {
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
        current = EventId.ofOutput(entry.place.incarnation(), RfqProtocol.SHARD, entry.place.commandNumber(),
                entry.place.count());
        try {
            handler.onRecord(entry.event, entry.place.recordNumber());
        } finally {
            saved = entry.place;
        }
        return true;
    }

    @Override
    public long position() {
        Place place = saved;
        return open && place != null ? place.recordNumber() : NO_POSITION;
    }

    @Override
    public long lag() {
        return open ? waiting.size() : UNKNOWN_LAG;
    }

    @Override
    public void close() {
        Reader open1 = reader;
        reader = null;
        if (open1 != null) {
            open1.close();
        }
        waiting.clear();
        open = false;
    }

    /// Reads what RFQ's output has, once what was read before is given.
    private void fill() {
        Reader open1 = reader;
        if (open1 == null) {
            return;
        }
        open1.poll();
        if (cold) {
            close();
            return;
        }
        String failure = open1.failure();
        if (failure != null && !failure.equals(reported)) {
            reported = failure;
            LOG.error("Event feed: RFQ's output is no longer read: {}. Clear the feed's checkpoint, or list the fork "
                    + "in market.output.resume-after-fork, and start the feed again", failure);
        }
    }

    /// The place to start after in RFQ's log; a saved place of another log starts RFQ again from its first record.
    private @Nullable Place startPlace(final int shard, final long firstIncarnation) {
        Place place = saved;
        if (place == null || place.firstIncarnation() == firstIncarnation) {
            return place;
        }
        LOG.warn("Event feed: RFQ's output is a new log (first incarnation {}); RFQ is read again from its first "
                + "record kept", Long.toHexString(firstIncarnation));
        cold = true;
        return null;
    }

    // ---- the state, in Topology B's runtime (the cluster runtime's is ClusterOutput's)

    @Override
    public String stateKey() {
        return ClusterOutput.STATE_KEY;
    }

    @Override
    public byte[] saveState() {
        Map<String, Place> places = new HashMap<>();
        placeInto(places);
        StateCodec out = StateCodec.writer();
        ClusterOutput.putPlaces(out, places);
        new BookDepths().save(out); // none: the state is of ClusterOutput's form
        return out.toByteArray();
    }

    @Override
    public void restoreState(final byte[] state) {
        restorePlace(ClusterOutput.getPlaces(StateCodec.reader(state)));
    }

    /// Opens a reader of RFQ's output.
    @FunctionalInterface
    public interface Readers {

        /// Opens a reader, polled by the feed's thread.
        ///
        /// @param rules the source's rules, by RFQ's shard number
        /// @param handler receives RFQ's events
        /// @return the reader, started
        Reader open(OutputFollower.Rules rules, RfqOutput.Handler handler);
    }

    /// A reader of RFQ's output, polled by the feed's thread.
    public interface Reader extends AutoCloseable {

        /// Reads what has arrived, giving it to the handler.
        ///
        /// @return the work done
        int poll();

        /// Why the reader stopped, if it has.
        ///
        /// @return the reason, or `null`
        @Nullable String failure();

        @Override
        void close();
    }

    /// One RFQ event waiting to be given.
    ///
    /// @param place its record's place
    /// @param event the event
    private record Entry(Place place, RfqEvent event) {
    }

    /// Receives the reader's events, on the feed thread.
    private final class Handler implements RfqOutput.Handler {

        @Override
        public void onEvent(final Place place, final RfqEvent event) {
            if (event.eventType() == RfqEvent.TRADE_EXECUTED) {
                waiting.addLast(new Entry(place, event));
            }
        }

        @Override
        public void startedAt(final long firstRecordNumber) {
            LOG.info("Event feed: RFQ's output read from its first record kept, record {}", firstRecordNumber);
        }

        @Override
        public void tookUpAtFork(final Place reached, final Place fork, final long boundary) {
            LOG.warn("Event feed: RFQ's place (record {}) is past the restore boundary {} of the fork to {}, listed in "
                    + "market.output.resume-after-fork: RFQ is read again from its first record kept",
                    reached.recordNumber(), boundary, Long.toHexString(fork.incarnation()));
            cold = true;
        }
    }
}
