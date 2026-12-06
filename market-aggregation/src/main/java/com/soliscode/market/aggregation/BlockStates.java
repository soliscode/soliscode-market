/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.KillSwitchScope;

/// T-0587 (ADR 059, sections 3 and 6) — a replica's blocks and breach states, for each shard, made
/// only from the shards' `KILL_SWITCH_ACK` and `BREACH_LEVEL_ACK` records.
///
/// | Table | Key | Values |
/// |---|---|---|
/// | kill switches | shard, scope, target | the latest blocking record, the record that began the block |
/// | breach states | shard, firm, limit | the latest record's values and number, the refusing state's first record |
///
/// **The record that began** a kill switch's block is the first blocking record of the target in
/// the shard after its release, or since the start: a repeated block does not move it, and a
/// release removes the row. A breach state is refusing while its action is
/// [BreachAction#REJECT_NEW] or stronger; the record that began it is the firm's, over both limits:
/// the first refusing record of either limit in the shard after a time when neither refused. A
/// repeat, a stronger action, or a limit that stops refusing while the other still refuses does not
/// move it; it ends when neither limit refuses, and a limit that is not refusing holds 0. A breach
/// record with no bits and [BreachAction#NONE] removes the row. That record is what a gateway's
/// sweep compares an order's origin with (ADR 059, section 3).
///
/// T-0588 (ADR 060, section 4): the **pending releases**, for each firm and limit, of shard 0 alone:
/// the number of a `BREACH_RELEASE_ACK` record, set by it and cleared by a `BREACH_LEVEL_ACK` of
/// shard 0 for the same firm and limit that names that release or a later one (the last release
/// its decider had applied). Kept apart from the breach rows, which a "none" state removes. The
/// deciding replica applies each of them; a checkpoint holds them, a read-back's answer does not.
///
/// The tables are a function of the records applied, held in maps ordered by their keys, so that
/// two replicas at the same places hold the same tables and write the same bytes.
///
/// Thread safety: none; the replica's one applying thread.
public final class BlockStates {

    /// A row of the kill switches' table.
    ///
    /// @param shard the shard whose record it is
    /// @param scope the kill switch's scope
    /// @param target the session, firm or account
    public record BlockKey(int shard, KillSwitchScope scope, int target) implements Comparable<BlockKey> {
        @Override
        public int compareTo(final BlockKey other) {
            int c = Integer.compare(shard, other.shard);
            if (c == 0) {
                c = Integer.compare(scope.wireValue(), other.scope.wireValue());
            }
            return c != 0 ? c : Integer.compare(target, other.target);
        }
    }

    /// A blocked target in a shard.
    ///
    /// @param latestRecord the number of the shard's latest record of the target
    /// @param firstRecord the number of the record that began its continuous block
    public record Block(long latestRecord, long firstRecord) {
    }

    /// A row of the breach states' table.
    ///
    /// @param shard the shard whose record it is
    /// @param firm the firm
    /// @param limit the limit
    public record BreachKey(int shard, int firm, BreachLimit limit) implements Comparable<BreachKey> {
        @Override
        public int compareTo(final BreachKey other) {
            int c = Integer.compare(shard, other.shard);
            if (c == 0) {
                c = Integer.compare(firm, other.firm);
            }
            return c != 0 ? c : Integer.compare(limit.wireValue(), other.limit.wireValue());
        }
    }

    /// A firm's breach state of one limit in a shard: the values of the shard's latest record of it.
    ///
    /// @param bits the limit's bit set of active levels
    /// @param action the limit's own action
    /// @param gapNanos the throttle's gap, in nanoseconds; 0 if none
    /// @param operatorLimit the highest limit under which an active `operator` level was set
    /// @param digest the digest of the list of levels that the bits index
    /// @param latestRecord the number of the latest record
    /// @param refusingSince the number of the record that began the firm's unbroken refusing interval
    ///        in the shard, over both limits ([BreachAction#REJECT_NEW] or stronger); 0 when this
    ///        limit's state is not refusing
    public record Breach(long bits, BreachAction action, long gapNanos, long operatorLimit, long digest,
            long latestRecord, long refusingSince) {
    }

    /// T-0588: a firm's limit, the key of the pending releases.
    ///
    /// @param firm the firm
    /// @param limit the limit
    public record ReleaseKey(int firm, BreachLimit limit) implements Comparable<ReleaseKey> {
        @Override
        public int compareTo(final ReleaseKey other) {
            int c = Integer.compare(firm, other.firm);
            return c != 0 ? c : Integer.compare(limit.wireValue(), other.limit.wireValue());
        }
    }

    /// The shard whose release records are read: the gateways send `BREACH_RELEASE` there.
    public static final int RELEASE_SHARD = 0;

    private final NavigableMap<BlockKey, Block> blocks = new TreeMap<>();
    private final NavigableMap<BreachKey, Breach> breaches = new TreeMap<>();
    private final NavigableMap<ReleaseKey, Long> pendingReleases = new TreeMap<>();
    /// T-0588: the number of the last breach record of each shard, firm and limit that was applied, a
    /// "none" state's too; for the deciding replica's resend rule (R1). Held in memory only: not in a
    /// checkpoint, so not compared between replicas, and empty again after a start.
    private final Map<BreachKey, Long> lastBreachRecords = new HashMap<>();
    /// T-0588: the release that each shard, firm and limit's last breach record names; in memory only, as above.
    private final Map<BreachKey, Long> lastReleasesReflected = new HashMap<>();

    /// Creates empty tables.
    public BlockStates() {
    }

    /// A shard's record of a kill switch or its release.
    ///
    /// @param key the shard, scope and target
    /// @param blocked `true` for a block, `false` for a release
    /// @param recordNumber the record's number
    public void killSwitch(final BlockKey key, final boolean blocked, final long recordNumber) {
        if (!blocked) {
            blocks.remove(key);
            return;
        }
        Block held = blocks.get(key);
        blocks.put(key, new Block(recordNumber, held == null ? recordNumber : held.firstRecord()));
    }

    /// A shard's record of a firm's breach level of one limit.
    ///
    /// @param key the shard, firm and limit
    /// @param bits the bit set
    /// @param action the limit's action
    /// @param gapNanos the throttle's gap
    /// @param operatorLimit the highest limit of the active `operator` levels
    /// @param digest the list's digest
    /// @param recordNumber the record's number
    /// @param releaseReflected T-0588: the shard-0 record number of the last release that the state's
    ///        decider had applied (0 if none); in shard 0, it clears a pending release at or below it
    public void breach(final BreachKey key, final long bits, final BreachAction action, final long gapNanos,
            final long operatorLimit, final long digest, final long recordNumber, final long releaseReflected) {
        lastBreachRecords.put(key, recordNumber);
        lastReleasesReflected.put(key, releaseReflected);
        if (key.shard() == RELEASE_SHARD && releaseReflected != 0L) {
            ReleaseKey release = new ReleaseKey(key.firm(), key.limit());
            Long pending = pendingReleases.get(release);
            if (pending != null && pending <= releaseReflected) {
                pendingReleases.remove(release);
            }
        }
        if (bits == 0L && action == BreachAction.NONE) {
            breaches.remove(key);
            return;
        }
        long since = action.refusesNew() ? firmRefusingSince(key, recordNumber) : 0L;
        breaches.put(key, new Breach(bits, action, gapNanos, operatorLimit, digest, recordNumber, since));
    }

    /// T-0587 review: the record that began the firm's unbroken refusing interval in the key's shard,
    /// for a record of the key's limit that refuses. The interval is the firm's, over both limits: it
    /// starts when no limit of the firm in the shard refused and one does, holds while any does, and
    /// ends when none does; a refusing row takes the start the firm already has in the shard, so every
    /// refusing row of a shard and firm holds the same start (the gateway's `LogBlocks` does the same).
    private long firmRefusingSince(final BreachKey key, final long recordNumber) {
        long since = 0L;
        for (final BreachLimit limit : BreachLimit.values()) {
            Breach held = breaches.get(limit == key.limit() ? key : new BreachKey(key.shard(), key.firm(), limit));
            if (held != null && held.refusingSince() != 0L && (since == 0L || held.refusingSince() < since)) {
                since = held.refusingSince();
            }
        }
        return since != 0L ? since : recordNumber;
    }

    /// T-0588 (ADR 060, section 4): shard 0's record of an operator's release of a firm's limit: it is
    /// pending until a state of that firm and limit names it. Records of other shards are passed by.
    ///
    /// @param shard the shard whose record it is
    /// @param firm the firm
    /// @param limit the limit
    /// @param recordNumber the record's number
    public void release(final int shard, final int firm, final BreachLimit limit, final long recordNumber) {
        if (shard == RELEASE_SHARD) {
            pendingReleases.put(new ReleaseKey(firm, limit), recordNumber);
        }
    }

    /// T-0588: the number of the last breach record of a shard, firm and limit applied since this
    /// replica started (a "none" state's too); 0 if none.
    ///
    /// @param key the shard, firm and limit
    /// @return the record number
    public long lastBreachRecord(final BreachKey key) {
        Long last = lastBreachRecords.get(key);
        return last == null ? 0L : last;
    }

    /// T-0588: the release that the last breach record of a shard, firm and limit applied since this replica
    /// started names (its decider's last applied release); 0 if none.
    ///
    /// @param key the shard, firm and limit
    /// @return the release's shard-0 record number
    public long lastReleaseReflected(final BreachKey key) {
        Long last = lastReleasesReflected.get(key);
        return last == null ? 0L : last;
    }

    /// T-0588: the pending releases, in key order: each firm and limit's release record in shard 0 that
    /// no state has named yet.
    ///
    /// @return a read-only view
    public NavigableMap<ReleaseKey, Long> pendingReleases() {
        return Collections.unmodifiableNavigableMap(pendingReleases);
    }

    /// T-0588: writes the pending releases, as a checkpoint holds them (not a read-back's answer):
    /// a count, then each firm, limit's wire value as a byte, and record number, in key order.
    void writePendingReleases(final DataOutputStream out) throws IOException {
        out.writeInt(pendingReleases.size());
        for (final Map.Entry<ReleaseKey, Long> row : pendingReleases.entrySet()) {
            out.writeInt(row.getKey().firm());
            out.writeByte(row.getKey().limit().wireValue());
            out.writeLong(row.getValue());
        }
    }

    /// T-0588: puts back a pending release that a checkpoint held.
    void restorePendingRelease(final ReleaseKey key, final long recordNumber) {
        pendingReleases.put(key, recordNumber);
    }

    /// The kill switches' table, in key order: only blocked targets.
    ///
    /// @return a read-only view
    public NavigableMap<BlockKey, Block> blocks() {
        return Collections.unmodifiableNavigableMap(blocks);
    }

    /// The breach states' table, in key order.
    ///
    /// @return a read-only view
    public NavigableMap<BreachKey, Breach> breaches() {
        return Collections.unmodifiableNavigableMap(breaches);
    }

    /// Writes both tables, as a checkpoint and a read-back's state hold them, big-endian: the kill
    /// switches (a count, then each row's shard, scope's wire value as a byte, target, latest and
    /// first record), then the breach states (a count, then each row's shard, firm, limit's wire
    /// value as a byte, bits, action's wire value as a byte, gap, operator limit, digest, latest
    /// record and the record that began the refusing state), each in key order.
    void write(final DataOutputStream out) throws IOException {
        out.writeInt(blocks.size());
        for (final Map.Entry<BlockKey, Block> row : blocks.entrySet()) {
            out.writeInt(row.getKey().shard());
            out.writeByte(row.getKey().scope().wireValue());
            out.writeInt(row.getKey().target());
            out.writeLong(row.getValue().latestRecord());
            out.writeLong(row.getValue().firstRecord());
        }
        out.writeInt(breaches.size());
        for (final Map.Entry<BreachKey, Breach> row : breaches.entrySet()) {
            Breach breach = row.getValue();
            out.writeInt(row.getKey().shard());
            out.writeInt(row.getKey().firm());
            out.writeByte(row.getKey().limit().wireValue());
            out.writeLong(breach.bits());
            out.writeByte(breach.action().wireValue());
            out.writeLong(breach.gapNanos());
            out.writeLong(breach.operatorLimit());
            out.writeLong(breach.digest());
            out.writeLong(breach.latestRecord());
            out.writeLong(breach.refusingSince());
        }
    }

    /// Puts back a kill switch's row that a checkpoint held.
    void restoreBlock(final BlockKey key, final Block block) {
        blocks.put(key, block);
    }

    /// Puts back a breach state's row that a checkpoint held.
    void restoreBreach(final BreachKey key, final Breach breach) {
        breaches.put(key, breach);
    }
}
