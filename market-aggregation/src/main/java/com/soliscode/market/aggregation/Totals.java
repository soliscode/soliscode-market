/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.Collections;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.TreeMap;
import java.util.TreeSet;

import com.soliscode.market.api.Notional;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.Side;

/// T-0584 (ADR 058, section 2) — a replica's totals: each firm's open exposure and resting orders,
/// each account's positions and daily volumes, all split by the producer (the gateway) whose
/// orders made them.
///
/// | Table | Key | Values |
/// |---|---|---|
/// | firms | firm, producer | open exposure (the sum of `firmCounted`), resting orders (of `restingCounted`) |
/// | positions | account, instrument, producer | quantity bought, quantity sold |
/// | volumes | account, instrument, producer, shard | quantity, notional on the block's basis |
///
/// The tables are a function of the records applied, held in maps ordered by their keys, so that
/// two replicas at the same places hold the same tables and write the same bytes. A row whose
/// values are all 0 is removed. Each change notes its key, for the next publication of changes.
///
/// Thread safety: none; the replica's one applying thread.
public final class Totals {

    /// T-0617 (ADR 067, section 10): RFQ's own producer slot, which no gateway has (gateways are 1 to 4093, 4094
    /// the deciding replica, 4095 the admin process). RFQ's trade legs count under it, in the daily volumes under
    /// RFQ's source slot, the one after the matching shards ([OrderRecords#rfqSlot]). The replicas' publications
    /// and read-back answers leave its rows out: every gateway counts RFQ's legs itself.
    public static final int RFQ_PRODUCER = 0;

    /// A row of the firms' table.
    ///
    /// @param firm the firm
    /// @param producer the producer
    public record FirmKey(int firm, int producer) implements Comparable<FirmKey> {
        @Override
        public int compareTo(final FirmKey other) {
            int byFirm = Integer.compare(firm, other.firm);
            return byFirm != 0 ? byFirm : Integer.compare(producer, other.producer);
        }
    }

    /// A row of the positions' table.
    ///
    /// @param account the account
    /// @param instrument the instrument
    /// @param producer the producer
    public record PositionKey(int account, int instrument, int producer) implements Comparable<PositionKey> {
        @Override
        public int compareTo(final PositionKey other) {
            int c = Integer.compare(account, other.account);
            if (c == 0) {
                c = Integer.compare(instrument, other.instrument);
            }
            return c != 0 ? c : Integer.compare(producer, other.producer);
        }
    }

    /// A row of the daily volumes' table.
    ///
    /// @param account the account
    /// @param instrument the instrument
    /// @param producer the producer
    /// @param shard the shard whose output carried the fills
    public record VolumeKey(int account, int instrument, int producer, int shard) implements Comparable<VolumeKey> {
        @Override
        public int compareTo(final VolumeKey other) {
            int c = Integer.compare(account, other.account);
            if (c == 0) {
                c = Integer.compare(instrument, other.instrument);
            }
            if (c == 0) {
                c = Integer.compare(producer, other.producer);
            }
            return c != 0 ? c : Integer.compare(shard, other.shard);
        }
    }

    /// Two values of a row: (exposure, resting), (bought, sold) or (quantity, notional).
    ///
    /// @param first the first
    /// @param second the second
    public record Values(long first, long second) {
        /// No value.
        public static final Values ZERO = new Values(0L, 0L);

        boolean isZero() {
            return first == 0L && second == 0L;
        }
    }

    /// What an open record counts in the firms' table: from its block in force.
    ///
    /// @param firm the order's firm
    /// @param producer the gateway that sent it
    /// @param exposure its `firmCounted`
    /// @param resting 1 if it is counted in its firm's resting orders, else 0
    public record Counted(int firm, int producer, long exposure, long resting) {
        /// Nothing counted.
        public static final Counted NONE = new Counted(0, 0, 0L, 0L);

        boolean counts() {
            return firm != 0 && (exposure != 0L || resting != 0L);
        }
    }

    /// What a fill of an order counts: from the order's block in force.
    ///
    /// @param account the order's account
    /// @param instrument its instrument
    /// @param producer the gateway that sent it
    /// @param side its side's wire value
    /// @param basis the notional basis the gateway applies
    public record Filler(int account, int instrument, int producer, int side, NotionalBasis basis) {
    }

    private final NavigableMap<FirmKey, Values> firms = new TreeMap<>();
    private final NavigableMap<PositionKey, Values> positions = new TreeMap<>();
    private final NavigableMap<VolumeKey, Values> volumes = new TreeMap<>();
    private final NavigableSet<FirmKey> changedFirms = new TreeSet<>();
    private final NavigableSet<PositionKey> changedPositions = new TreeSet<>();
    private final NavigableSet<VolumeKey> changedVolumes = new TreeSet<>();
    private boolean placesChanged;

    /// Creates empty totals.
    public Totals() {
    }

    /// An open record starts to count, or its block in force is replaced by a replace's.
    ///
    /// @param counted what it counts
    public void open(final Counted counted) {
        if (counted.counts()) {
            addFirm(new FirmKey(counted.firm(), counted.producer()), counted.exposure(), counted.resting());
        }
    }

    /// An open record stops counting: it ended, or a replace's block replaces its own.
    ///
    /// @param counted what it counted
    public void close(final Counted counted) {
        if (counted.counts()) {
            addFirm(new FirmKey(counted.firm(), counted.producer()), -counted.exposure(), -counted.resting());
        }
    }

    /// A fill of an order with a record: its position and its daily volume.
    ///
    /// @param filler what the order's block says of it
    /// @param shard the shard whose output reported the fill
    /// @param quantity the fill's quantity
    /// @param price the fill's price
    public void fill(final Filler filler, final int shard, final long quantity, final long price) {
        PositionKey position = new PositionKey(filler.account(), filler.instrument(), filler.producer());
        Values held = positions.getOrDefault(position, Values.ZERO);
        Values next = filler.side() == Side.BUY.wireValue()
                ? new Values(Notional.add(held.first(), quantity), held.second())
                : new Values(held.first(), Notional.add(held.second(), quantity));
        put(positions, changedPositions, position, next);
        VolumeKey volume = new VolumeKey(filler.account(), filler.instrument(), filler.producer(), shard);
        Values day = volumes.getOrDefault(volume, Values.ZERO);
        put(volumes, changedVolumes, volume, new Values(Notional.add(day.first(), quantity),
                Notional.add(day.second(), filler.basis().notional(quantity, price))));
    }

    /// A shard's end-of-day cut: that shard's daily volumes go to 0.
    ///
    /// @param shard the shard
    public void dayEnd(final int shard) {
        volumes.entrySet().removeIf(row -> {
            if (row.getKey().shard() == shard) {
                changedVolumes.add(row.getKey());
                return true;
            }
            return false;
        });
    }

    /// A shard's place moved: the next publication says so even if no row changed.
    public void placeMoved() {
        placesChanged = true;
    }

    private void addFirm(final FirmKey key, final long exposure, final long resting) {
        Values held = firms.getOrDefault(key, Values.ZERO);
        put(firms, changedFirms, key, new Values(Notional.add(held.first(), exposure), held.second() + resting));
    }

    private static <K> void put(final Map<K, Values> table, final NavigableSet<K> changed, final K key,
            final Values values) {
        if (values.isZero()) {
            table.remove(key);
        } else {
            table.put(key, values);
        }
        changed.add(key);
    }

    /// The firms' table, in key order.
    ///
    /// @return a read-only view
    public NavigableMap<FirmKey, Values> firms() {
        return Collections.unmodifiableNavigableMap(firms);
    }

    /// The positions' table, in key order.
    ///
    /// @return a read-only view
    public NavigableMap<PositionKey, Values> positions() {
        return Collections.unmodifiableNavigableMap(positions);
    }

    /// The daily volumes' table, in key order.
    ///
    /// @return a read-only view
    public NavigableMap<VolumeKey, Values> volumes() {
        return Collections.unmodifiableNavigableMap(volumes);
    }

    /// The keys changed since the last [#clearChanges], in key order: a key that left its table
    /// is among them, with [Values#ZERO].
    ///
    /// @return the changed keys of the firms' table
    public NavigableSet<FirmKey> changedFirms() {
        return Collections.unmodifiableNavigableSet(changedFirms);
    }

    /// As [#changedFirms], for positions.
    ///
    /// @return the changed keys
    public NavigableSet<PositionKey> changedPositions() {
        return Collections.unmodifiableNavigableSet(changedPositions);
    }

    /// As [#changedFirms], for daily volumes.
    ///
    /// @return the changed keys
    public NavigableSet<VolumeKey> changedVolumes() {
        return Collections.unmodifiableNavigableSet(changedVolumes);
    }

    /// Whether anything changed since the last [#clearChanges]: a row, or a place.
    ///
    /// @return `true` if so
    public boolean changed() {
        return placesChanged || !changedFirms.isEmpty() || !changedPositions.isEmpty() || !changedVolumes.isEmpty();
    }

    /// Forgets the changes: they were published.
    public void clearChanges() {
        changedFirms.clear();
        changedPositions.clear();
        changedVolumes.clear();
        placesChanged = false;
    }

    /// Puts back a firm's row that a checkpoint held.
    void restoreFirm(final FirmKey key, final Values values) {
        firms.put(key, values);
    }

    /// Puts back a position's row that a checkpoint held.
    void restorePosition(final PositionKey key, final Values values) {
        positions.put(key, values);
    }

    /// Puts back a daily volume's row that a checkpoint held.
    void restoreVolume(final VolumeKey key, final Values values) {
        volumes.put(key, values);
    }
}
