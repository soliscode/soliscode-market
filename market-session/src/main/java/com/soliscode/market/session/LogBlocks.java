/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLongArray;

import org.agrona.collections.Long2LongHashMap;
import org.agrona.collections.LongHashSet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.KillSwitchScope;

/// T-0587 (ADR 059, sections 3, 5 and 6) — the blocks that come from the matching shards' records:
/// each shard's last record of each kill-switch target (`KILL_SWITCH_ACK`), and of each firm's breach
/// level of each limit (`BREACH_LEVEL_ACK`), as this gateway has read them, or as a read-back
/// installed them.
///
/// **What it derives.** A target is blocked if **any** shard holds it blocked. A firm's action is the
/// **strongest** over both limits and every shard, and its throttle's gap the **largest** among the
/// `throttle` records it holds for the firm. For the second sweep (section 3) it also keeps, for each
/// shard, the record from which the shard has held a target blocked without a break (a repeat does not
/// move it; a release ends it), and for a firm the record from which a shard has held it refusing new
/// orders without a break (`reject-new` or stronger under either limit: a limit that stops refusing
/// while the other still refuses does not move it; [#firmRefusingSince]).
///
/// **The read path.** The derived values are an immutable [View] of Agrona primitive maps, built again
/// on each change and published through one volatile field: the order path reads it with no lock, no
/// boxing and no allocation (one volatile read and one map lookup per question). Changes are rare (an
/// operator's kill switch, a level that a limit passes); reads are each order's.
///
/// Thread safety: the writers (the outbound poller's thread, and a read-back's thread before the
/// gateway serves) are serialised on this object; any thread reads.
public final class LogBlocks implements BreachReports {

    /// [View#killSwitchSince] and [View#refusingSince] when the shard does not hold the target blocked.
    public static final long NOT_BLOCKED = -1L;

    private static final Logger LOG = LoggerFactory.getLogger(LogBlocks.class);
    /// The bits of [View#firmState] that hold the action; the gap is above them.
    private static final int ACTION_BITS = 3;
    private static final long ACTION_MASK = (1L << ACTION_BITS) - 1;
    private static final BreachAction[] ACTIONS = BreachAction.values();

    /// What a writer does when a shard's record releases a kill-switch target.
    @FunctionalInterface
    public interface ReleaseListener {
        /// A shard's record released a target.
        ///
        /// @param scope the kill switch's scope
        /// @param target the session, firm or account
        void released(KillSwitchScope scope, int target);
    }

    /// Each shard's kill switches: the record that began each continuous block. Guarded by `this`.
    private final Map<BlockKey, Long> blocks = new HashMap<>();
    /// Each shard's breach states, by firm and limit. Guarded by `this`.
    private final Map<BreachKey, Breach> breaches = new HashMap<>();
    /// How many records of each shard, firm and limit were taken, a release's too: the decider's
    /// proof that a shard has written a record since it sent ([BreachDecider]). Guarded by `this`.
    private final Map<BreachKey, Long> breachRecords = new HashMap<>();
    private volatile View view = View.EMPTY;
    private volatile ReleaseListener releaseListener = (scope, target) -> { };
    /// The requests refused for each action, by its wire value.
    private final AtomicLongArray refused = new AtomicLongArray(ACTIONS.length);

    /// Creates an empty store.
    public LogBlocks() {
        // nothing blocked
    }

    /// Sets what is told of each release record of a kill-switch target ([KillSwitchRegistry]: on a
    /// matching cluster the record wins over a local block).
    ///
    /// @param listener the listener; it must not block
    public void onRelease(final ReleaseListener listener) {
        this.releaseListener = listener;
    }

    /// The derived values now, for the order path.
    ///
    /// @return the view; immutable
    public View view() {
        return view;
    }

    // -------------------------------------------------------------------------
    // Writers
    // -------------------------------------------------------------------------

    /// A shard's record of a kill switch or its release.
    ///
    /// @param shard the shard
    /// @param scope the scope
    /// @param target the session, firm or account
    /// @param blocked `true` for a block, `false` for a release
    /// @param recordNumber the record's number in the shard
    public void killSwitch(final int shard, final KillSwitchScope scope, final int target, final boolean blocked,
            final long recordNumber) {
        synchronized (this) {
            BlockKey key = new BlockKey(shard, scope, target);
            if (blocked) {
                blocks.putIfAbsent(key, recordNumber); // a repeat does not move the first record
            } else {
                blocks.remove(key);
            }
            rebuild();
        }
        if (!blocked) {
            releaseListener.released(scope, target);
        }
    }

    /// A shard's record of a firm's breach level of one limit.
    ///
    /// @param shard the shard
    /// @param firm the firm
    /// @param limit the limit
    /// @param bits the limit's bit set
    /// @param action the limit's own action
    /// @param gapNanos the throttle's gap; 0 if none
    /// @param operatorLimit the highest limit under which an active `operator` level was set
    /// @param digest the digest of the list that the bits index
    /// @param recordNumber the record's number in the shard
    public synchronized void breach(final int shard, final int firm, final BreachLimit limit, final long bits,
            final BreachAction action, final long gapNanos, final long operatorLimit, final long digest,
            final long recordNumber) {
        BreachKey key = new BreachKey(shard, firm, limit);
        breachRecords.merge(key, 1L, Long::sum);
        if (bits == 0L && action == BreachAction.NONE) {
            breaches.remove(key);
        } else {
            long since = action.refusesNew() ? firmRefusingSince(key, recordNumber) : 0L;
            breaches.put(key, new Breach(bits, action, gapNanos, operatorLimit, digest, recordNumber, since));
        }
        rebuild();
    }

    /// T-0587 review: the record that began the firm's unbroken refusing interval in the key's shard,
    /// for a record of the key's limit that refuses. The interval is the firm's, over both limits: it
    /// starts when no limit of the firm in the shard refused and one does, holds while any does, and
    /// ends when none does. So a refusing row takes the start that the firm already has in the shard
    /// (its own, while it refuses, or the other limit's), and only a firm with no refusing row starts
    /// a new interval at this record. Every refusing row of a shard and firm holds the same start.
    ///
    /// @param key the shard, firm and limit of the record
    /// @param recordNumber the record's number
    /// @return the interval's first record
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

    /// A read-back's blocked target, with the record that began its continuous block (section 6).
    ///
    /// @param shard the shard
    /// @param scope the scope
    /// @param target the session, firm or account
    /// @param firstRecord the record that began the block
    public synchronized void installBlock(final int shard, final KillSwitchScope scope, final int target,
            final long firstRecord) {
        blocks.put(new BlockKey(shard, scope, target), firstRecord);
        rebuild();
    }

    /// A read-back's breach state of one firm, limit and shard (section 6).
    ///
    /// @param shard the shard
    /// @param firm the firm
    /// @param limit the limit
    /// @param state its values
    public synchronized void installBreach(final int shard, final int firm, final BreachLimit limit,
            final Breach state) {
        BreachKey key = new BreachKey(shard, firm, limit);
        breaches.put(key, state);
        breachRecords.merge(key, 1L, Long::sum);
        rebuild();
    }

    /// Forgets everything: a read-back that starts again, or the test reset.
    public synchronized void clear() {
        blocks.clear();
        breaches.clear();
        breachRecords.clear();
        rebuild();
    }

    // -------------------------------------------------------------------------
    // The decider's reads (ADR 059, section 2): not the order path
    // -------------------------------------------------------------------------

    /// A shard's last record of a firm's breach level of one limit.
    ///
    /// @param shard the shard
    /// @param firm the firm
    /// @param limit the limit
    /// @return the record's values, or `null` when the shard holds no level of it
    @Override
    public synchronized @Nullable Breach breachOf(final int shard, final int firm, final BreachLimit limit) {
        return breaches.get(new BreachKey(shard, firm, limit));
    }

    /// How many records of a shard, firm and limit were taken (a release's and a read-back's too):
    /// it grows with each, so a decider that notes it when it sends knows when the shard has written
    /// one since.
    ///
    /// @param shard the shard
    /// @param firm the firm
    /// @param limit the limit
    /// @return the count
    @Override
    public synchronized long breachRecords(final int shard, final int firm, final BreachLimit limit) {
        Long count = breachRecords.get(new BreachKey(shard, firm, limit));
        return count == null ? 0L : count;
    }

    /// Every shard's breach states, as the decider takes them up at its start (a copy).
    ///
    /// @return the states, each with its shard, firm and limit
    @Override
    public synchronized List<ShardBreach> breaches() {
        List<ShardBreach> all = new ArrayList<>(breaches.size());
        for (final Map.Entry<BreachKey, Breach> row : breaches.entrySet()) {
            BreachKey key = row.getKey();
            all.add(new ShardBreach(key.shard(), key.firm(), key.limit(), row.getValue()));
        }
        return all;
    }

    /// Builds the view again from the tables, logs each firm whose action changed, and publishes it.
    private void rebuild() {
        View before = view;
        View after = View.of(blocks, breaches);
        view = after;
        warnChanges(before, after);
    }

    private static void warnChanges(final View before, final View after) {
        for (final long firm : after.firms()) {
            BreachAction was = before.firmAction((int) firm);
            BreachAction now = after.firmAction((int) firm);
            if (was != now) {
                LOG.warn("Breach level: firm {} is now at {} (was {})", firm, now, was);
            }
        }
        for (final long firm : before.firms()) {
            if (!after.firms().contains(firm)) {
                LOG.warn("Breach level: firm {} is now at {} (was {})", firm, BreachAction.NONE,
                        before.firmAction((int) firm));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Reporting
    // -------------------------------------------------------------------------

    /// Counts a request that a breach level refused. No allocation.
    ///
    /// @param action the action that refused it
    public void refused(final BreachAction action) {
        refused.incrementAndGet(action.wireValue());
    }

    /// The requests refused under an action, since the start.
    ///
    /// @param action the action
    /// @return the count
    public long refusedCount(final BreachAction action) {
        return refused.get(action.wireValue());
    }

    /// The firms whose derived action is `action` now.
    ///
    /// @param action the action
    /// @return the count
    public int firmsAt(final BreachAction action) {
        return view.firmsAt(action);
    }

    /// The targets of a scope that any shard holds blocked, ascending (a copy), for `QUERY_BLOCKED`.
    ///
    /// @param scope the scope
    /// @return the targets
    public synchronized List<Integer> blockedTargets(final KillSwitchScope scope) {
        List<Integer> targets = new ArrayList<>();
        for (final BlockKey key : blocks.keySet()) {
            if (key.scope() == scope && !targets.contains(key.target())) {
                targets.add(key.target());
            }
        }
        Collections.sort(targets);
        return targets;
    }

    // -------------------------------------------------------------------------
    // Types
    // -------------------------------------------------------------------------

    /// A shard's kill switch of one target.
    ///
    /// @param shard the shard
    /// @param scope the scope
    /// @param target the session, firm or account
    private record BlockKey(int shard, KillSwitchScope scope, int target) {
    }

    /// A shard's breach state of one firm and limit.
    ///
    /// @param shard the shard
    /// @param firm the firm
    /// @param limit the limit
    private record BreachKey(int shard, int firm, BreachLimit limit) {
    }

    /// A shard's last record of a firm's breach level of one limit.
    ///
    /// @param bits the limit's bit set
    /// @param action the limit's own action
    /// @param gapNanos the throttle's gap; 0 if none
    /// @param operatorLimit the highest limit under which an active `operator` level was set
    /// @param digest the digest of the list that the bits index
    /// @param latestRecord the number of the record
    /// @param refusingSince the record that began the firm's unbroken refusing interval in the shard,
    ///        over both limits ([#firmRefusingSince]); 0 when this limit does not refuse
    public record Breach(long bits, BreachAction action, long gapNanos, long operatorLimit, long digest,
            long latestRecord, long refusingSince) {
    }

    /// A shard's breach state of one firm and limit, as [#breaches] lists them.
    ///
    /// @param shard the shard
    /// @param firm the firm
    /// @param limit the limit
    /// @param state the shard's last record of it
    public record ShardBreach(int shard, int firm, BreachLimit limit, Breach state) {
    }

    /// The derived values, immutable once published: read by any thread with no lock and no
    /// allocation.
    public static final class View {

        private static final int FIRMS_CAPACITY = 8;
        private static final float FIRMS_LOAD = 0.65f;

        /// Nothing blocked.
        static final View EMPTY = new View(new LongHashSet(), new Long2LongHashMap(0L),
                new Long2LongHashMap(NOT_BLOCKED), new Long2LongHashMap(NOT_BLOCKED));

        /// `scope << 32 | target`, for a target that any shard holds blocked.
        private final LongHashSet anyBlocked;
        /// By firm, `gap << 3 | action` over every limit and shard; 0 for none.
        private final Long2LongHashMap firmStates;
        /// `shard << 34 | scope << 32 | target` to the record that began the block.
        private final Long2LongHashMap shardBlocks;
        /// `shard << 32 | firm` to the record that began the firm's unbroken refusing interval in the
        /// shard (every refusing row holds it; the minimum is taken for safety).
        private final Long2LongHashMap shardRefusing;
        /// The firms with a level. Its iterator is made for each walk (no shared iterator), since the
        /// poller walks a view that is already published.
        private final LongHashSet firms = new LongHashSet(FIRMS_CAPACITY, FIRMS_LOAD, false);
        /// By action's wire value, the firms whose derived action it is: read by the metrics thread
        /// with no walk of a shared iterator.
        private final int[] firmsByAction = new int[BreachAction.values().length];

        private View(final LongHashSet anyBlockedArg, final Long2LongHashMap firmStatesArg,
                final Long2LongHashMap shardBlocksArg, final Long2LongHashMap shardRefusingArg) {
            this.anyBlocked = anyBlockedArg;
            this.firmStates = firmStatesArg;
            this.shardBlocks = shardBlocksArg;
            this.shardRefusing = shardRefusingArg;
            Long2LongHashMap.KeyIterator keys = firmStatesArg.keySet().iterator();
            while (keys.hasNext()) {
                long firm = keys.nextValue();
                firms.add(firm);
                firmsByAction[actionOf(firmStatesArg.get(firm)).wireValue()]++;
            }
        }

        /// The firms whose derived action is `action`, counted when the view was made.
        ///
        /// @param action the action
        /// @return the count
        int firmsAt(final BreachAction action) {
            return firmsByAction[action.wireValue()];
        }

        private static View of(final Map<BlockKey, Long> blocks, final Map<BreachKey, Breach> breaches) {
            if (blocks.isEmpty() && breaches.isEmpty()) {
                return EMPTY;
            }
            LongHashSet any = new LongHashSet();
            Long2LongHashMap byShard = new Long2LongHashMap(NOT_BLOCKED);
            for (final Map.Entry<BlockKey, Long> row : blocks.entrySet()) {
                BlockKey key = row.getKey();
                any.add(targetKey(key.scope(), key.target()));
                byShard.put(shardTargetKey(key.shard(), key.scope(), key.target()), row.getValue().longValue());
            }
            Long2LongHashMap states = new Long2LongHashMap(0L);
            Long2LongHashMap refusing = new Long2LongHashMap(NOT_BLOCKED);
            for (final Map.Entry<BreachKey, Breach> row : breaches.entrySet()) {
                BreachKey key = row.getKey();
                Breach breach = row.getValue();
                long held = states.get(key.firm());
                int action = Math.max(actionWire(held), breach.action().wireValue());
                long gap = breach.action() == BreachAction.THROTTLE
                        ? Math.max(gapOf(held), breach.gapNanos()) : gapOf(held);
                if (action != 0 || gap != 0L) {
                    states.put(key.firm(), gap << ACTION_BITS | action);
                }
                if (breach.action().refusesNew() && breach.refusingSince() != 0L) {
                    long firmShard = shardFirmKey(key.shard(), key.firm());
                    long since = refusing.get(firmShard);
                    refusing.put(firmShard, since == NOT_BLOCKED ? breach.refusingSince()
                            : Math.min(since, breach.refusingSince()));
                }
            }
            return new View(any, states, byShard, refusing);
        }

        /// Whether nothing is blocked and no firm has a level: the sweep's fast path.
        ///
        /// @return `true` when empty
        public boolean isEmpty() {
            return anyBlocked.isEmpty() && firmStates.isEmpty();
        }

        /// Whether any shard holds the session, the firm or the account blocked. No allocation.
        ///
        /// @param sessionId the session
        /// @param firmId the firm, 0 for none
        /// @param accountId the account, 0 for none
        /// @return `true` if any of the three is blocked
        public boolean isBlocked(final int sessionId, final int firmId, final int accountId) {
            LongHashSet any = anyBlocked;
            return !any.isEmpty() && (any.contains(targetKey(KillSwitchScope.SESSION, sessionId))
                    || (firmId != 0 && any.contains(targetKey(KillSwitchScope.FIRM, firmId)))
                    || (accountId != 0 && any.contains(targetKey(KillSwitchScope.ACCOUNT, accountId))));
        }

        /// A firm's derived state in one long, for [#actionOf] and [#gapOf]: one lookup on the order
        /// path. No allocation.
        ///
        /// @param firmId the firm
        /// @return the state; 0 for none
        public long firmState(final int firmId) {
            return firmStates.get(firmId);
        }

        /// A firm's derived action.
        ///
        /// @param firmId the firm
        /// @return the strongest action over both limits and every shard
        public BreachAction firmAction(final int firmId) {
            return actionOf(firmStates.get(firmId));
        }

        /// The record from which a shard has held a kill-switch target blocked without a break.
        ///
        /// @param shard the shard
        /// @param scope the scope
        /// @param target the session, firm or account
        /// @return the record, or [#NOT_BLOCKED]
        public long killSwitchSince(final int shard, final KillSwitchScope scope, final int target) {
            return shardBlocks.get(shardTargetKey(shard, scope, target));
        }

        /// The record from which a shard has held a firm refusing new orders without a break, over both
        /// limits (a limit's release while the other still refuses does not move it).
        ///
        /// @param shard the shard
        /// @param firmId the firm
        /// @return the record, or [#NOT_BLOCKED]
        public long refusingSince(final int shard, final int firmId) {
            return shardRefusing.get(shardFirmKey(shard, firmId));
        }

        /// The firms with a level.
        ///
        /// @return the firms
        LongHashSet firms() {
            return firms;
        }
    }

    /// The action in a [View#firmState].
    ///
    /// @param state the state
    /// @return the action
    public static BreachAction actionOf(final long state) {
        int wire = actionWire(state);
        return wire < ACTIONS.length ? ACTIONS[wire] : BreachAction.HALT;
    }

    /// The throttle's gap in a [View#firmState].
    ///
    /// @param state the state
    /// @return the gap in nanoseconds; 0 if none
    public static long gapOf(final long state) {
        return state >>> ACTION_BITS;
    }

    private static int actionWire(final long state) {
        return (int) (state & ACTION_MASK);
    }

    private static long targetKey(final KillSwitchScope scope, final int target) {
        return (long) scope.wireValue() << 32 | (target & 0xFFFF_FFFFL);
    }

    private static long shardTargetKey(final int shard, final KillSwitchScope scope, final int target) {
        return (long) shard << 34 | targetKey(scope, target);
    }

    private static long shardFirmKey(final int shard, final int firm) {
        return (long) shard << 32 | (firm & 0xFFFF_FFFFL);
    }
}
