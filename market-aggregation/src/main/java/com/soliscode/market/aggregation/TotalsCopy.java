/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLongArray;

import com.soliscode.market.api.Notional;
import com.soliscode.market.api.PublishedTotals;
import com.soliscode.market.cluster.ShardFreshness;

/// T-0584 (ADR 058, sections 4 and 5) — a gateway's copy of the other gateways' shares of the
/// published totals, and its age.
///
/// The totals thread applies publications ([#applyWhole], [#applyChanges]) and refreshes each
/// shard's evidence ([#refreshEvidence]); the order-entry threads read the sums and the age without
/// a lock and with no allocation. A whole publication's sums are built in new tables and then
/// published at once, so a reader never sees half of one.
///
/// Thread safety: the apply and refresh methods from one thread; the [PublishedTotals] methods from
/// any.
public final class TotalsCopy implements PublishedTotals {

    private final ShardFreshness[] shards;
    private final AtomicLongArray evidence;
    private final long[] places;
    private final Map<Totals.FirmKey, Totals.Values> firmRows = new HashMap<>();
    private final Map<Totals.PositionKey, Totals.Values> positionRows = new HashMap<>();
    private final Map<Totals.VolumeKey, Totals.Values> volumeRows = new HashMap<>();
    private final Map<Long, long[]> firmSums = new HashMap<>();
    private final Map<Long, long[]> positionSums = new HashMap<>();
    private final Map<Long, long[]> volumeSums = new HashMap<>();
    private volatile PairTable firms = new PairTable();
    private volatile PairTable positions = new PairTable();
    private volatile PairTable volumes = new PairTable();
    private volatile boolean held;
    private volatile long lastAccepted;

    /// Creates an empty copy: no copy yet, so its age is infinite.
    ///
    /// @param shardEvidence each shard's evidence, by shard number
    public TotalsCopy(final List<ShardFreshness> shardEvidence) {
        this.shards = shardEvidence.toArray(new ShardFreshness[0]);
        this.evidence = new AtomicLongArray(shards.length);
        this.places = new long[shards.length];
        for (int shard = 0; shard < shards.length; shard++) {
            evidence.set(shard, ShardFreshness.STALE);
        }
    }

    @Override
    public Pair firm(final int firmId) {
        return held ? firms.get(firmId) : Pair.ZERO; // a dropped copy reads as none (ADR 058, section 5)
    }

    @Override
    public Pair position(final int accountId, final int instrumentId) {
        return held ? positions.get(accountKey(accountId, instrumentId)) : Pair.ZERO;
    }

    @Override
    public Pair dailyVolume(final int accountId, final int instrumentId) {
        return held ? volumes.get(accountKey(accountId, instrumentId)) : Pair.ZERO;
    }

    @Override
    public long ageNanos(final long nowNanos) {
        if (!held) {
            return Long.MAX_VALUE;
        }
        long age = nowNanos - lastAccepted;
        for (int shard = 0; shard < shards.length; shard++) {
            long since = evidence.get(shard);
            if (since == ShardFreshness.STALE) {
                return Long.MAX_VALUE;
            }
            if (since != ShardFreshness.NONE) {
                age = Math.max(age, nowNanos - since);
            }
        }
        return Math.max(age, 0L);
    }

    /// The firms' table, for a test of how it is written.
    ///
    /// @return the table in use
    PairTable firmTable() {
        return firms;
    }

    /// Whether the copy holds a publication.
    ///
    /// @return `true` once a whole publication was applied, until the copy is dropped
    public boolean held() {
        return held;
    }

    /// Replaces the copy with a whole publication.
    ///
    /// @param body the publication's body
    /// @param nowNanos when it was accepted
    public void applyWhole(final TotalsProtocol.Body body, final long nowNanos) {
        checkShards(body);
        firmRows.clear();
        positionRows.clear();
        volumeRows.clear();
        firmSums.clear();
        positionSums.clear();
        volumeSums.clear();
        PairTable newFirms = new PairTable();
        PairTable newPositions = new PairTable();
        PairTable newVolumes = new PairTable();
        rows(body, newFirms, newPositions, newVolumes);
        firms = newFirms;
        positions = newPositions;
        volumes = newVolumes;
        accept(body, nowNanos);
    }

    /// Applies the next publication of changes, in sequence.
    ///
    /// @param body the publication's body
    /// @param nowNanos when it was accepted
    public void applyChanges(final TotalsProtocol.Body body, final long nowNanos) {
        checkShards(body);
        rows(body, firms, positions, volumes);
        accept(body, nowNanos);
    }

    /// Drops the copy: a gap, another replica's start, or a change of replica. Its age is infinite
    /// until the next whole publication.
    public void drop() {
        held = false;
    }

    private void checkShards(final TotalsProtocol.Body body) {
        if (body.records().length != shards.length) {
            throw new IllegalArgumentException("a publication of " + body.records().length + " shards; this gateway "
                    + "reads " + shards.length);
        }
    }

    private void accept(final TotalsProtocol.Body body, final long nowNanos) {
        System.arraycopy(body.records(), 0, places, 0, places.length);
        refreshEvidence(nowNanos);
        lastAccepted = nowNanos;
        held = true;
    }

    /// Takes each shard's evidence again against the copy's places: new records and acknowledgements
    /// can bring it earlier than it was. Called after each publication, and often between them.
    ///
    /// @param nowNanos the gateway's clock
    public void refreshEvidence(final long nowNanos) {
        for (int shard = 0; shard < shards.length; shard++) {
            evidence.set(shard, shards[shard].evidenceAfter(places[shard], nowNanos));
        }
    }

    /// Applies a publication's rows to the sums, then publishes each changed key's new sum once, so that a
    /// key that two rows change (one producer's share down, another's up) is never read between them.
    private void rows(final TotalsProtocol.Body body, final PairTable firmTable, final PairTable positionTable,
            final PairTable volumeTable) {
        Set<Long> firmKeys = new LinkedHashSet<>();
        Set<Long> positionKeys = new LinkedHashSet<>();
        Set<Long> volumeKeys = new LinkedHashSet<>();
        for (final TotalsProtocol.FirmRow row : body.firms()) {
            Totals.Values old = put(firmRows, row.key(), row.values());
            firmKeys.add(add(firmSums, (long) row.key().firm(), old, row.values()));
        }
        for (final TotalsProtocol.PositionRow row : body.positions()) {
            Totals.Values old = put(positionRows, row.key(), row.values());
            positionKeys.add(add(positionSums, accountKey(row.key().account(), row.key().instrument()), old,
                    row.values()));
        }
        for (final TotalsProtocol.VolumeRow row : body.volumes()) {
            Totals.Values old = put(volumeRows, row.key(), row.values());
            volumeKeys.add(add(volumeSums, accountKey(row.key().account(), row.key().instrument()), old,
                    row.values()));
        }
        publish(firmSums, firmTable, firmKeys);
        publish(positionSums, positionTable, positionKeys);
        publish(volumeSums, volumeTable, volumeKeys);
    }

    private static void publish(final Map<Long, long[]> sums, final PairTable table, final Set<Long> keys) {
        for (final Long key : keys) {
            long[] sum = sums.get(key);
            table.put(key, sum == null ? Pair.ZERO : new Pair(sum[0], sum[1]));
        }
    }

    private static <K> Totals.Values put(final Map<K, Totals.Values> rows, final K key, final Totals.Values values) {
        Totals.Values old = values.first() == 0L && values.second() == 0L ? rows.remove(key) : rows.put(key, values);
        return old == null ? Totals.Values.ZERO : old;
    }

    /// The sum of a key over the other producers (and shards), changed by one row. A saturated value
    /// stays saturated: an exact sum is not needed past it.
    ///
    /// @return the key
    private static long add(final Map<Long, long[]> sums, final long key, final Totals.Values old,
            final Totals.Values values) {
        long[] sum = sums.computeIfAbsent(key, k -> new long[2]);
        sum[0] = Notional.add(sum[0], values.first() - old.first());
        sum[1] = Notional.add(sum[1], values.second() - old.second());
        return key;
    }

    private static long accountKey(final int accountId, final int instrumentId) {
        return ((long) accountId << 32) | (instrumentId & 0xFFFF_FFFFL);
    }
}
