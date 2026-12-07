/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.audit.AuditRecord;
import com.soliscode.market.audit.AuditSource;
import com.soliscode.market.audit.AuditStore;
import com.soliscode.market.audit.OutputPlace;
import com.soliscode.market.audit.TradeDateFunction;
import com.soliscode.market.audit.TradeRecord;
import com.soliscode.market.audit.TradeRecords;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

/// T-0524 (ADR 063, section 2): audit's source on a matching cluster: every shard's trades, read from each shard's
/// output recording by an [OutputFollower] that the recorder's thread drives, and keyed by each record's identity.
///
/// - **Where:** gateway 1 only. Nothing is read until [#release], which the gateway calls once it has read its
///   state back: a spare that waits for the binding reads nothing.
/// - **Places:** each shard's reader starts after the place the store keeps for that shard in the recording's log
///   (by the log's first incarnation), or at the first record kept, and says so. The records of a batch and the
///   place reached in each shard are written together ([AuditStore#writeOutput]).
/// - **Stops:** a shard whose every follower starts after its place (R8), or whose place is past a fork the
///   operator has not listed (R4), stops reading, and the error is logged; the other shards are read on.
///
/// Thread safety: the recorder's thread, but for [#release].
final class ClusterAuditSource implements AuditSource {

    /// The source's id in the recorder's log.
    static final int ID = 16;

    private static final Logger LOG = LoggerFactory.getLogger(ClusterAuditSource.class);
    /// How often places that moved with no trade (market data, other reports) are written anyway.
    private static final long PLACES_ONLY_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final Supplier<OutputFollower.Settings> settings;
    private final OutputFollower.ForkList resumeAfterFork;
    private final TradeDateFunction tradeDates;
    private final SbeCodec codec = new SbeCodec();
    private final ByteBuffer decodeBuffer = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
    private final UnsafeBuffer decodeView = new UnsafeBuffer(decodeBuffer);
    private final Map<Integer, OutputPlace> reached = new LinkedHashMap<>();
    private final Map<Integer, String> reported = new LinkedHashMap<>();
    private volatile boolean released;
    private @Nullable AuditStore store;
    private @Nullable OutputFollower follower;
    private @Nullable List<AuditRecord> batch;
    private int trades;
    private long lastPlacesNanos;
    /// Whether the last poll gave the recorder something to write: the recorder polls again only once that is
    /// written, so the places it carried can be forgotten then, and not before.
    private boolean lastGave;

    /// Creates the source. Nothing is read until [#release].
    ///
    /// @param settingsArg where the follower reads from, read when it starts
    /// @param resumeAfterForkArg the forks the operator listed (`market.output.resume-after-fork`)
    /// @param tradeDatesArg the trading dates
    ClusterAuditSource(final Supplier<OutputFollower.Settings> settingsArg,
            final OutputFollower.ForkList resumeAfterForkArg, final TradeDateFunction tradeDatesArg) {
        this.settings = settingsArg;
        this.resumeAfterFork = resumeAfterForkArg;
        this.tradeDates = tradeDatesArg;
    }

    /// The gateway is the gateway: reading may start.
    void release() {
        released = true;
    }

    @Override
    public int id() {
        return ID;
    }

    @Override
    public boolean durable() {
        return true;
    }

    @Override
    public void begin(final AuditStore storeArg) {
        this.store = storeArg;
    }

    @Override
    public int poll(final List<AuditRecord> into, final int max) {
        AuditStore kept = store;
        if (!released || kept == null) {
            return 0;
        }
        OutputFollower reading = follower;
        if (reading == null) {
            reading = start(kept);
        }
        beginBatch(into);
        try {
            reading.poll();
        } finally {
            batch = null;
        }
        reportFailures(reading);
        return endBatch(System.nanoTime());
    }

    /// Starts a batch: the places of the last batch that the recorder was given are written (it polls only after a
    /// write), so they are forgotten; places not given yet are kept, for the next write (Codex's review of T-0524: a
    /// shard that went quiet would otherwise never have its last place written).
    void beginBatch(final List<AuditRecord> into) {
        if (lastGave) {
            reached.clear();
        }
        lastGave = false;
        batch = into;
        trades = 0;
    }

    /// One record read in the batch: its shard's place, and whether it gave a trade.
    void noteRecord(final int shard, final OutputPlace at, final boolean trade) {
        reached.put(shard, at);
        if (trade) {
            trades++;
        }
    }

    /// Ends a batch: the trades it read, or 1 now and then for the places alone, or 0 (the places are kept).
    int endBatch(final long nowNanos) {
        if (trades > 0) {
            lastPlacesNanos = nowNanos;
            lastGave = true;
            return trades;
        }
        if (!reached.isEmpty() && nowNanos - lastPlacesNanos > PLACES_ONLY_NANOS) {
            lastPlacesNanos = nowNanos;
            lastGave = true;
            return 1; // the places alone, now and then, so a restart does not read far again
        }
        return 0;
    }

    private OutputFollower start(final AuditStore kept) {
        OutputFollower.Rules rules = new OutputFollower.Rules(
                (shard, firstIncarnation) -> place(kept.outputPlace(shard, firstIncarnation)), true, resumeAfterFork);
        OutputFollower started = new OutputFollower(settings.get(), rules, new Handler(), "audit-output");
        started.startPolled();
        follower = started;
        LOG.info("Audit: order-book trades from every shard's output recording ({} shards)",
                settings.get().shards().size());
        return started;
    }

    private void reportFailures(final OutputFollower reading) {
        for (int shard = 0; shard < settings.get().shards().size(); shard++) {
            String failure = reading.failure(shard);
            if (failure != null && !failure.equals(reported.get(shard))) {
                reported.put(shard, failure);
                LOG.error("Audit: shard {} is no longer recorded: {}. Clear its place (audit_output_places, or the "
                        + "audit directory's output-places), or list the fork in market.output.resume-after-fork, and "
                        + "start the gateway again", shard, failure);
            }
        }
    }

    /// Why a shard is no longer read.
    ///
    /// @param shard the shard
    /// @return the error, or `null` while it is read (or before reading starts)
    @Nullable String failure(final int shard) {
        OutputFollower reading = follower;
        return reading == null ? null : reading.failure(shard);
    }

    @Override
    public @Nullable List<OutputPlace> outputPlaces() {
        return new ArrayList<>(reached.values());
    }

    @Override
    public long position() {
        return 0L;
    }

    @Override
    public void close() {
        OutputFollower reading = follower;
        follower = null;
        if (reading != null) {
            reading.close();
        }
    }

    /// A follower's place as audit keeps it.
    ///
    /// @param place the place
    /// @return audit's
    static OutputPlace outputPlace(final Place place) {
        return new OutputPlace(place.firstIncarnation(), place.incarnation(), place.shard(), place.commandNumber(),
                place.count(), place.recordNumber(), place.logPosition());
    }

    /// Audit's place as a follower takes it.
    ///
    /// @param place audit's place, or `null`
    /// @return the follower's, or `null`
    static @Nullable Place place(final @Nullable OutputPlace place) {
        return place == null ? null : new Place(place.firstIncarnation(), place.incarnation(), place.shard(),
                place.commandNumber(), place.count(), place.recordNumber(), place.logPosition());
    }

    /// The follower's records, on the recorder's thread (the follower is polled).
    private final class Handler implements OutputFollower.Handler {

        @Override
        public void onRecord(final int shard, final Place place, final DirectBuffer buffer, final int offset,
                final int length) {
            OutputPlace at = outputPlace(place);
            TradeRecord record = null;
            int kindField = buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET);
            if (ClusterProtocol.kindOf(kindField) == ClusterProtocol.OUT_EVENT) {
                decodeView.putBytes(0, buffer, offset + ClusterProtocol.OUT_BODY_OFFSET,
                        length - ClusterProtocol.OUT_BODY_OFFSET);
                MatchingEvent event = codec.decode(decodeBuffer, 0);
                record = TradeRecords.ofOutput(event, at, tradeDates);
            }
            List<AuditRecord> into = batch;
            if (record != null && into != null) {
                into.add(record);
            }
            noteRecord(shard, at, record != null);
        }

        @Override
        public void startedAt(final int shard, final long firstRecordNumber) {
            LOG.info("Audit: no place kept for shard {} in its log; recording from the first record kept, record {}",
                    shard, firstRecordNumber);
        }

        @Override
        public void tookUpAtFork(final int shard, final Place had, final Place fork, final long boundary) {
            LOG.warn("Audit: shard {} takes up at the fork to incarnation {} (record {}), as listed in "
                    + "market.output.resume-after-fork: its place, record {} of incarnation {} at log position {}, was "
                    + "past the restore boundary {}; what it recorded of the lost end of the log stays", shard,
                    Long.toHexString(fork.incarnation()), fork.recordNumber(), had.recordNumber(),
                    Long.toHexString(had.incarnation()), had.logPosition(), boundary);
        }
    }
}
