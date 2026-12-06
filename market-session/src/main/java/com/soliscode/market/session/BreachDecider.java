/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.agrona.collections.IntHashSet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;

/// T-0587 (ADR 059, sections 2 and 4) — the decider: the one process of a venue that enters and
/// leaves firms' breach levels, gateway 1 on a matching cluster and the one session process
/// elsewhere.
///
/// **When it runs.** Never on the order path: [#tick] is called on the gateway's totals thread after
/// each step (with the count of publications it has accepted, so a new publication is evaluated at
/// once), or on a thread of its own where there is no copy of the totals; it evaluates every
/// [#EVALUATE_NANOS] besides, for the gateway's own changes.
///
/// **What it does.** For each firm and limit with levels it evaluates the firm's total against its
/// limit ([BreachEvaluation]) and, when the limit's state changes, sends one `BREACH_LEVEL` with the
/// whole state to every shard ([Sender]). It sends it to each shard until that shard's output reports
/// it (R1): a shard has reported it when [LogBlocks] holds a record of the shard that states it and was
/// taken after the last send; one that has not is sent it again every `resendNanos`. A newer state
/// replaces an older for the shards that have not reported it; a shard that was sent the older one is
/// sent the newer even if its last record already states it, since the older is still on its way.
/// Off a cluster ([#localApply]) the state is applied to [LogBlocks] (as shard 0) before it is sent,
/// as Feature 020's first step applies a kill switch, and a send that the transport takes is the end
/// of it.
///
/// **Its start** ([#start], once the gateway has read its state back) takes up what each shard has
/// reported: for each firm and limit the union of the shards' bits and the highest limit under which
/// an `operator` level was set, if every shard's state is under this decider's list; otherwise it
/// holds, unchanged, the reported state with the strongest action, logs it at WARN, and evaluates the
/// firm's limit by its own list only after an operator's release.
///
/// **On a matching cluster** (T-0588, ADR 060) the decider is the deciding replica's, and reads the
/// shards' reports from the replica's tables ([BreachReports]). An operator's release reaches it as a
/// record of shard 0 ([#applyRelease]); it applies each once, and answers each with a state sent to
/// shard 0 even when the state did not change, so that the replica's pending release ends. Every
/// state it sends names the last release it has applied for the firm and limit
/// ([Sender#send(int, int, BreachLimit, BreachState, long)]).
///
/// Thread safety: every method holds the decider's lock; the admin thread's [#release] waits for a
/// tick at most.
public final class BreachDecider implements BreachReleases {

    /// How often the decider evaluates, for the gateway's own changes.
    public static final long EVALUATE_NANOS = TimeUnit.MILLISECONDS.toNanos(10);
    /// How long a shard is given to report a state before it is sent it again, by default.
    public static final long DEFAULT_RESEND_NANOS = TimeUnit.SECONDS.toNanos(1);
    /// T-0588: the shard whose records carry operators' releases on a matching cluster.
    public static final int RELEASE_SHARD = 0;

    private static final Logger LOG = LoggerFactory.getLogger(BreachDecider.class);
    private static final long NEVER = Long.MIN_VALUE;
    private static final BreachLimit[] LIMITS = BreachLimit.values();
    private static final int ACTIONS = BreachAction.values().length;

    /// A firm's total and limit.
    public interface Totals {
        /// The firm's total: the gateway's own count plus the other producers' shares.
        ///
        /// @param firm the firm
        /// @param limit the limit
        /// @return the total
        long total(int firm, BreachLimit limit);

        /// The firm's resolved limit now.
        ///
        /// @param firm the firm
        /// @param limit the limit
        /// @return the limit; 0 or less for none
        long limit(int firm, BreachLimit limit);
    }

    /// Sends a `BREACH_LEVEL` to one shard.
    @FunctionalInterface
    public interface Sender {
        /// Sends a firm's state of one limit to one shard.
        ///
        /// @param shard the shard
        /// @param firm the firm
        /// @param limit the limit
        /// @param state the whole state
        /// @return `true` if the transport took it
        boolean send(int shard, int firm, BreachLimit limit, BreachState state);

        /// T-0588 (ADR 060, section 4): sends a firm's state of one limit to one shard, naming the last
        /// release the decider has applied for the firm and limit. By default the release is not sent
        /// (off a cluster there is none).
        ///
        /// @param shard the shard
        /// @param firm the firm
        /// @param limit the limit
        /// @param state the whole state
        /// @param releaseReflected the shard-0 record number of the last release applied; 0 if none
        /// @return `true` if the transport took it
        default boolean send(final int shard, final int firm, final BreachLimit limit, final BreachState state,
                final long releaseReflected) {
            return send(shard, firm, limit, state);
        }
    }

    private final BreachLevelLists lists;
    private final BreachReports reports;
    /// Off a cluster: the gateway's blocks, to which each state is applied before it is sent.
    private final @Nullable LogBlocks localBlocks;
    private final int shards;
    private final Sender sender;
    private final boolean localApply;
    private final Totals totals;
    private final Supplier<int[]> firms;
    private final LongSupplier clock;
    private final long resendNanos;
    private final Map<Key, Entry> entries = new LinkedHashMap<>();
    /// T-0588: the shard-0 record number of the last release applied, for each firm and limit; kept
    /// while the decider runs (an entry with no level is removed, this is not).
    private final Map<Key, Long> releasesApplied = new HashMap<>();
    /// T-0588: set while a release is applied, so that every state it produces goes to shard 0 (its answer),
    /// even when shard 0 states it already.
    private boolean answering;
    /// The levels set and released, by the level's action: `action * 2` set, `+ 1` released.
    private final AtomicLongArray decided = new AtomicLongArray(ACTIONS * 2);
    /// Off a cluster: told of a firm whose applied state cancels (`cancel-all` or `halt`).
    private volatile IntConsumer cancelling = firm -> { };
    private boolean started;
    private long lastEvaluation = NEVER;
    private long lastPublications = Long.MIN_VALUE;

    /// Creates the decider; it decides nothing before [#start].
    ///
    /// @param listsArg the levels' lists
    /// @param blocksArg the shards' records, which tell whether a shard has reported a state
    /// @param shardsArg the number of shards (1 off a cluster)
    /// @param senderArg sends a state to a shard
    /// @param localApplyArg off a cluster: apply each state to `blocks` before it is sent, and take a
    ///        send as reported
    /// @param totalsArg the firms' totals and limits
    /// @param firmsArg the firms to evaluate (the configured firms); the decider adds those it holds a
    ///        state of
    /// @param clockArg the monotonic clock (`System::nanoTime`)
    /// @param resendNanosArg how long a shard is given to report a state before it is sent it again
    public BreachDecider(final BreachLevelLists listsArg, final LogBlocks blocksArg, final int shardsArg,
            final Sender senderArg, final boolean localApplyArg, final Totals totalsArg, final Supplier<int[]> firmsArg,
            final LongSupplier clockArg, final long resendNanosArg) {
        this(listsArg, blocksArg, localApplyArg ? blocksArg : null, shardsArg, senderArg, totalsArg, firmsArg, clockArg,
                resendNanosArg);
    }

    /// T-0588 (ADR 060) — creates the decider of a matching cluster's deciding replica, which reads the
    /// shards' reports from the replica's tables; it decides nothing before [#start].
    ///
    /// @param listsArg the levels' lists
    /// @param reportsArg the shards' reports
    /// @param shardsArg the number of shards
    /// @param senderArg sends a state to a shard
    /// @param totalsArg the firms' totals and limits
    /// @param firmsArg the firms to evaluate; the decider adds those it holds a state of
    /// @param clockArg the monotonic clock (`System::nanoTime`)
    /// @param resendNanosArg how long a shard is given to report a state before it is sent it again
    public BreachDecider(final BreachLevelLists listsArg, final BreachReports reportsArg, final int shardsArg,
            final Sender senderArg, final Totals totalsArg, final Supplier<int[]> firmsArg,
            final LongSupplier clockArg, final long resendNanosArg) {
        this(listsArg, reportsArg, null, shardsArg, senderArg, totalsArg, firmsArg, clockArg, resendNanosArg);
    }

    private BreachDecider(final BreachLevelLists listsArg, final BreachReports reportsArg,
            final @Nullable LogBlocks localBlocksArg, final int shardsArg, final Sender senderArg,
            final Totals totalsArg, final Supplier<int[]> firmsArg, final LongSupplier clockArg,
            final long resendNanosArg) {
        if (shardsArg < 1) {
            throw new IllegalArgumentException("no shards");
        }
        this.lists = listsArg;
        this.reports = reportsArg;
        this.localBlocks = localBlocksArg;
        this.shards = shardsArg;
        this.sender = senderArg;
        this.localApply = localBlocksArg != null;
        this.totals = totalsArg;
        this.firms = firmsArg;
        this.clock = clockArg;
        this.resendNanos = resendNanosArg;
    }

    /// T-0587 review (ADR 059, section 5): off a cluster, sets what is told of a firm whose state, as
    /// the decider applies it to [LogBlocks], cancels (`cancel-all` or `halt`): the block sweep, which
    /// ends the gateway's suspended orders of the firm ([BlockSweep#endSuspended]). Off a cluster the
    /// engine's record of the state goes to the event log alone, which the gateway may never read
    /// (Topology A with no persistence), so the decider ends them itself as it applies the state; the
    /// sweep ends each order once, whoever asks. Called on the decider's thread with its lock held.
    ///
    /// @param listener is given the firm
    public void onCancelling(final IntConsumer listener) {
        this.cancelling = listener;
    }

    // -------------------------------------------------------------------------
    // Start
    // -------------------------------------------------------------------------

    /// Takes up what each shard has reported ([LogBlocks], as the read-back installed it), sends each
    /// shard whose state differs the state taken up, and evaluates every firm. Called once, when the
    /// gateway has read its state back (at once off a cluster, where blocks start empty).
    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        long now = clock.getAsLong();
        Map<Key, List<LogBlocks.ShardBreach>> reported = new HashMap<>();
        for (final LogBlocks.ShardBreach breach : reports.breaches()) {
            reported.computeIfAbsent(new Key(breach.firm(), breach.limit()), k -> new ArrayList<>()).add(breach);
        }
        for (final Map.Entry<Key, List<LogBlocks.ShardBreach>> row : reported.entrySet()) {
            takeUp(row.getKey(), row.getValue(), now);
        }
        LOG.info("Breach levels: the decider took up {} firm limits from the shards ({}); lists: {}", reported.size(),
                shards, lists);
        evaluateAll(now);
        lastEvaluation = now;
    }

    private void takeUp(final Key key, final List<LogBlocks.ShardBreach> reported, final long now) {
        long digest = lists.listFor(key.firm(), key.limit()).digest();
        boolean foreign = false;
        for (final LogBlocks.ShardBreach breach : reported) {
            foreign |= breach.state().digest() != digest;
        }
        Entry entry = new Entry();
        if (!foreign) {
            BreachLevelList list = lists.listFor(key.firm(), key.limit());
            long bits = 0L;
            long operatorLimit = 0L;
            for (final LogBlocks.ShardBreach breach : reported) {
                bits |= breach.state().bits();
                operatorLimit = Math.max(operatorLimit, breach.state().operatorLimit());
            }
            bits &= (1L << list.size()) - 1L;
            entry.state = bits == 0L ? BreachState.NONE
                    : new BreachState(bits, list.actionOf(bits), list.gapOf(bits),
                            (bits & list.operatorMask()) == 0L ? 0L : operatorLimit, digest);
        } else {
            LogBlocks.ShardBreach strongest = reported.get(0);
            for (final LogBlocks.ShardBreach breach : reported) {
                if (breach.state().action().wireValue() > strongest.state().action().wireValue()) {
                    strongest = breach;
                }
            }
            entry.state = BreachState.of(strongest.state());
            entry.held = true;
            LOG.warn("Breach level: firm {} {}: the shards report a state under another list than this decider's "
                    + "(digest {} of shard {}, this decider's {}): it is held as it is, {}, until an operator "
                    + "releases it (BREACH_RELEASE)", key.firm(), key.limit(), Long.toHexString(
                            strongest.state().digest()), strongest.shard(), Long.toHexString(digest),
                    entry.state);
        }
        entries.put(key, entry);
        entry.pending = pending(key, entry.state, null);
        push(key, entry, now);
    }

    /// Whether [#start] has run.
    ///
    /// @return `true` once started
    public synchronized boolean started() {
        return started;
    }

    // -------------------------------------------------------------------------
    // Tick
    // -------------------------------------------------------------------------

    /// One step of the decider's thread: evaluates every firm when a publication was accepted since
    /// the last step or [#EVALUATE_NANOS] have passed, and sends again what a shard has not reported.
    /// Does nothing before [#start].
    ///
    /// @param publications the count of publications of the totals accepted so far (0 with none)
    public synchronized void tick(final long publications) {
        if (!started) {
            return;
        }
        long now = clock.getAsLong();
        boolean published = publications != lastPublications;
        lastPublications = publications;
        if (published || now - lastEvaluation >= EVALUATE_NANOS) {
            lastEvaluation = now;
            evaluateAll(now);
        }
        Iterator<Map.Entry<Key, Entry>> rows = entries.entrySet().iterator();
        while (rows.hasNext()) {
            Map.Entry<Key, Entry> row = rows.next();
            Entry entry = row.getValue();
            if (entry.pending != null) {
                push(row.getKey(), entry, now);
            }
            if (entry.pending == null && entry.state.isNone() && !entry.held) {
                rows.remove();
            }
        }
    }

    private void evaluateAll(final long now) {
        IntHashSet seen = new IntHashSet();
        for (final int firm : firms.get()) {
            if (seen.add(firm)) {
                evaluateFirm(firm, now);
            }
        }
        for (final Key key : new ArrayList<>(entries.keySet())) {
            if (seen.add(key.firm())) {
                evaluateFirm(key.firm(), now);
            }
        }
    }

    private void evaluateFirm(final int firm, final long now) {
        for (final BreachLimit limit : LIMITS) {
            Key key = new Key(firm, limit);
            Entry entry = entries.get(key);
            BreachLevelList list = lists.listFor(firm, limit);
            if (entry == null && list.isEmpty()) {
                continue;
            }
            if (entry != null && entry.held) {
                continue;
            }
            BreachState from = entry == null ? BreachState.NONE : entry.state;
            evaluate(key, entry, list, from, now);
        }
    }

    /// Evaluates a firm's limit from a state (the one held, or one an operator's release left) and
    /// sends the outcome if it differs from the state last sent.
    private void evaluate(final Key key, final @Nullable Entry held, final BreachLevelList list,
            final BreachState from, final long now) {
        long total = totals.total(key.firm(), key.limit());
        long limit = totals.limit(key.firm(), key.limit());
        long bits = from.digest() == list.digest() ? from.bits() : 0L;
        BreachEvaluation.Outcome outcome = BreachEvaluation.evaluate(list, bits, from.operatorLimit(), total, limit);
        BreachState after = outcome.bits() == 0L ? BreachState.NONE
                : new BreachState(outcome.bits(), list.actionOf(outcome.bits()), list.gapOf(outcome.bits()),
                        outcome.operatorLimit(), list.digest());
        BreachState before = held == null ? BreachState.NONE : held.state;
        if (after.equals(before)) {
            return;
        }
        report(key, list, before, after, total, limit);
        Entry entry = held;
        if (entry == null) {
            entry = new Entry();
            entries.put(key, entry);
        }
        change(key, entry, after, now);
    }

    /// Sets a new state and sends it.
    private void change(final Key key, final Entry entry, final BreachState after, final long now) {
        entry.state = after;
        entry.pending = pending(key, after, entry.pending);
        LogBlocks local = localBlocks;
        if (local != null) {
            local.breach(0, key.firm(), key.limit(), after.bits(), after.action(), after.gapNanos(),
                    after.operatorLimit(), after.digest(), 0L);
            if (local.view().firmAction(key.firm()).isCancelling()) {
                cancelling.accept(key.firm()); // the firm's suspended orders end (section 5)
            }
        }
        push(key, entry, now);
    }

    /// A state on its way, naming the last release applied for its firm and limit.
    private Pending pending(final Key key, final BreachState state, final @Nullable Pending older) {
        Long release = releasesApplied.get(key);
        Pending made = new Pending(state, shards, older, release == null ? 0L : release);
        made.answer[RELEASE_SHARD] |= answering;
        return made;
    }

    /// Sends the pending state to each shard that has not reported it, as is due.
    private void push(final Key key, final Entry entry, final long now) {
        Pending pending = Objects.requireNonNull(entry.pending, "pending");
        boolean all = true;
        for (int shard = 0; shard < shards; shard++) {
            if (!pending.done[shard]) {
                pending.done[shard] = pushShard(key, pending, shard, now);
                all &= pending.done[shard];
            }
        }
        if (all) {
            entry.pending = null;
        }
    }

    private boolean pushShard(final Key key, final Pending pending, final int shard, final long now) {
        if (localApply) {
            return sender.send(shard, key.firm(), key.limit(), pending.state);
        }
        LogBlocks.Breach reported = reports.breachOf(shard, key.firm(), key.limit());
        long records = reports.breachRecords(shard, key.firm(), key.limit());
        if (pending.sentAt[shard] != NEVER) {
            if (pending.state.reportedBy(reported) && records > pending.recordsAtSend[shard]
                    && answered(key, pending, shard)) {
                return true;
            }
            if (now - pending.sentAt[shard] < resendNanos) {
                return false;
            }
        } else if (!pending.inFlight[shard] && !pending.answer[shard] && pending.state.reportedBy(reported)) {
            return true; // the shard states it already, and nothing older is on its way to it
        }
        if (sender.send(shard, key.firm(), key.limit(), pending.state, pending.releaseReflected)) {
            if (pending.sentAt[shard] != NEVER) {
                LOG.warn("Breach level: firm {} {}: shard {} has not reported {} in {} ms; sent again", key.firm(),
                        key.limit(), shard, pending.state, TimeUnit.NANOSECONDS.toMillis(now - pending.sentAt[shard]));
            }
            pending.sentAt[shard] = now;
            pending.recordsAtSend[shard] = records;
        }
        return false;
    }

    /// T-0588: whether a shard's record answers the pending state's release, where it is a release's answer: an
    /// older identical state still on its way must not count as the answer (Codex's branch review).
    private boolean answered(final Key key, final Pending pending, final int shard) {
        return !pending.answer[shard]
                || reports.releaseReflected(shard, key.firm(), key.limit()) >= pending.releaseReflected;
    }

    /// Logs and counts each level set and released.
    private void report(final Key key, final BreachLevelList list, final BreachState before, final BreachState after,
            final long total, final long limit) {
        long beforeBits = before.digest() == list.digest() ? before.bits() : 0L;
        for (int i = 0; i < list.size(); i++) {
            long bit = 1L << i;
            boolean was = (beforeBits & bit) != 0L;
            boolean is = (after.bits() & bit) != 0L;
            if (was == is) {
                continue;
            }
            BreachLevel level = list.level(i);
            decided.incrementAndGet(level.action().wireValue() * 2 + (is ? 0 : 1));
            LOG.warn("Breach level {}: firm {} {} level {} (above {} %, {}, release {}): total {} of limit {}; the "
                    + "limit's action is now {}", is ? "set" : "released", key.firm(), key.limit(), i, level.at(),
                    level.action(), level.release(), total, limit, after.action());
        }
    }

    // -------------------------------------------------------------------------
    // Release
    // -------------------------------------------------------------------------

    @Override
    public synchronized Outcome release(final int firm, final BreachLimit limit) {
        if (!started) {
            return new Outcome(false, "the deciding gateway has not yet taken up the shards' breach levels; "
                    + "try again once it serves");
        }
        return releaseLevels(firm, limit, clock.getAsLong());
    }

    /// T-0588 (ADR 060, section 4): applies an operator's release that shard 0 recorded, on a matching
    /// cluster's deciding replica: once for each record (a record at or below the last one applied for
    /// the firm and limit changes nothing), as [#release] does, and answers it with the firm's state of
    /// that limit, sent to shard 0 even when it did not change, naming the release; the replica's pending
    /// release ends when shard 0 records the answer.
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @param recordNumber the release's record number in shard 0
    /// @return `false` if not applied because the decider has not started (it is applied once it has)
    public synchronized boolean applyRelease(final int firm, final BreachLimit limit, final long recordNumber) {
        if (!started) {
            return false;
        }
        Key key = new Key(firm, limit);
        Long applied = releasesApplied.get(key);
        if (applied != null && recordNumber <= applied) {
            return true;
        }
        long now = clock.getAsLong();
        releasesApplied.put(key, recordNumber);
        Entry before = entries.get(key);
        Pending sending = before == null ? null : before.pending;
        Outcome outcome;
        answering = true;
        try {
            outcome = releaseLevels(firm, limit, now);
        } finally {
            answering = false;
        }
        LOG.warn("Breach level: firm {} {}: the operator's release of shard 0's record {} applied: {}", firm, limit,
                recordNumber, outcome.text());
        Entry entry = entries.computeIfAbsent(key, k -> new Entry());
        if (entry.pending == null || entry.pending == sending) {
            // The state did not change, so nothing names the release yet: answer it to shard 0.
            entry.pending = pending(key, entry.state, entry.pending);
            entry.pending.answer[RELEASE_SHARD] = true;
            push(key, entry, now);
        }
        return true;
    }

    /// T-0588: the shard-0 record number of the last release applied for a firm and limit.
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @return the record number; 0 if none
    public synchronized long releaseApplied(final int firm, final BreachLimit limit) {
        Long applied = releasesApplied.get(new Key(firm, limit));
        return applied == null ? 0L : applied;
    }

    private Outcome releaseLevels(final int firm, final BreachLimit limit, final long now) {
        Key key = new Key(firm, limit);
        Entry entry = entries.get(key);
        if (entry == null || entry.state.isNone()) {
            return new Outcome(true, "firm " + firm + " " + limit + ": no breach level to release");
        }
        BreachLevelList list = lists.listFor(firm, limit);
        BreachState from;
        String what;
        long released = 0L;
        if (entry.held) {
            entry.held = false;
            from = BreachState.NONE;
            what = "the state held under another list (" + entry.state + ") is released";
            LOG.warn("Breach level: firm {} {}: an operator released the state held under another list, {}", firm,
                    limit, entry.state);
            decided.incrementAndGet(entry.state.action().wireValue() * 2 + 1);
        } else {
            released = entry.state.bits() & list.operatorMask();
            long bits = entry.state.bits() & ~list.operatorMask();
            if (bits == entry.state.bits()) {
                return new Outcome(true, "firm " + firm + " " + limit + ": no operator level to release ("
                        + entry.state.action() + " releases by itself)");
            }
            from = bits == 0L ? BreachState.NONE
                    : new BreachState(bits, list.actionOf(bits), list.gapOf(bits), 0L, list.digest());
            what = "its operator levels are released";
            LOG.warn("Breach level: firm {} {}: an operator released its operator levels (bits {} of {})", firm,
                    limit, Long.toBinaryString(entry.state.bits() & list.operatorMask()),
                    Long.toBinaryString(entry.state.bits()));
        }
        evaluate(key, entry, list, from, now);
        if (entry.state.digest() == list.digest() && (entry.state.bits() & released) != 0L) {
            // Set again at once: the total is still above the levels' thresholds (section 4).
            return new Outcome(true, "firm " + firm + " " + limit + ": " + what + ", and levels " + Long.toBinaryString(
                    entry.state.bits() & released) + " set again at once: the total is still above them; the limit's "
                    + "action is " + entry.state.action());
        }
        return new Outcome(true, "firm " + firm + " " + limit + ": " + what + "; the limit's action is now "
                + entry.state.action());
    }

    /// Forgets every state the decider holds, and what is on its way: the test reset, which clears the
    /// shards' books and the gateway's records of their blocks.
    public synchronized void reset() {
        entries.clear();
    }

    // -------------------------------------------------------------------------
    // Reporting
    // -------------------------------------------------------------------------

    /// The levels set under an action, since the start.
    ///
    /// @param action the level's action
    /// @return the count
    public long setCount(final BreachAction action) {
        return decided.get(action.wireValue() * 2);
    }

    /// The levels released under an action, since the start.
    ///
    /// @param action the level's action
    /// @return the count
    public long releasedCount(final BreachAction action) {
        return decided.get(action.wireValue() * 2 + 1);
    }

    /// The state the decider holds for a firm and limit.
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @return the state; [BreachState#NONE] if none
    public synchronized BreachState stateOf(final int firm, final BreachLimit limit) {
        Entry entry = entries.get(new Key(firm, limit));
        return entry == null ? BreachState.NONE : entry.state;
    }

    /// Whether the decider holds a firm's limit unchanged under another list, until a release.
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @return `true` if held
    public synchronized boolean held(final int firm, final BreachLimit limit) {
        Entry entry = entries.get(new Key(firm, limit));
        return entry != null && entry.held;
    }

    /// Whether a state of a firm and limit is still on its way to a shard.
    ///
    /// @param firm the firm
    /// @param limit the limit
    /// @return `true` while some shard has not reported it
    public synchronized boolean pending(final int firm, final BreachLimit limit) {
        Entry entry = entries.get(new Key(firm, limit));
        return entry != null && entry.pending != null;
    }

    // -------------------------------------------------------------------------
    // Types
    // -------------------------------------------------------------------------

    /// A firm's limit.
    ///
    /// @param firm the firm
    /// @param limit the limit
    private record Key(int firm, BreachLimit limit) {
    }

    /// What the decider holds of a firm's limit.
    private static final class Entry {
        private BreachState state = BreachState.NONE;
        /// A state taken up under another list, kept as it is until an operator's release.
        private boolean held;
        private @Nullable Pending pending;
    }

    /// A state on its way to the shards.
    private static final class Pending {
        private final BreachState state;
        /// T-0588: the last release applied for the firm and limit, which the state names.
        private final long releaseReflected;
        /// T-0588: the shards that are sent the state even if they state it already: shard 0, when it
        /// answers a release.
        private final boolean[] answer;
        private final boolean[] done;
        private final long[] sentAt;
        private final long[] recordsAtSend;
        /// The shards to which an older state was sent and not reported: they are sent this one whatever
        /// their last record says.
        private final boolean[] inFlight;

        Pending(final BreachState stateArg, final int shards, final @Nullable Pending older,
                final long releaseReflectedArg) {
            this.state = stateArg;
            this.releaseReflected = releaseReflectedArg;
            this.answer = new boolean[shards];
            this.done = new boolean[shards];
            this.sentAt = new long[shards];
            this.recordsAtSend = new long[shards];
            this.inFlight = new boolean[shards];
            Arrays.fill(sentAt, NEVER);
            if (older != null) {
                for (int shard = 0; shard < shards; shard++) {
                    inFlight[shard] = older.inFlight[shard] || (older.sentAt[shard] != NEVER && !older.done[shard]);
                    // T-0588: a release's answer not yet sent is carried by the state that replaces it.
                    answer[shard] = older.answer[shard] && older.sentAt[shard] == NEVER;
                }
            }
        }
    }
}
