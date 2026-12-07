/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongConsumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.session.ArtioOutboundEventPoller;

/// T-0523 (ADR 061, section 3): what the end-of-day run knows of each shard's business date, learned
/// only from the shards' `DAY_CLOSED` records (and, at a gateway's start on a matching cluster, from the
/// read-back, which a replica made from the same records). In memory: made from the log, not a second
/// store. A shard is unknown until its first record after the process starts.
///
/// It also collects the answers to one close at a time, matched by the command's venue id, for the run
/// to wait on ([#expect], [#await]); when the last shard answers a close the run no longer waits on,
/// the completion listener is told.
///
/// Thread safety: synchronized; records arrive on the outbound poller's thread, the run reads on its own.
public final class ShardDays implements ArtioOutboundEventPoller.DayClosedListener {

    /// A shard's day state.
    ///
    /// @param closedDate the last date it closed, or its starting point; 0 for none
    /// @param atStart whether that date is only a starting point
    /// @param startDate its starting point, 0 for none
    /// @param firstClosedDate the date of its first close, 0 for none
    public record Day(long closedDate, boolean atStart, long startDate, long firstClosedDate) {

        /// The first date this shard's log can settle: the day after its starting point, or the date of its
        /// first close.
        ///
        /// @param otherwise the date when the shard has neither
        /// @return the date
        public LocalDate firstSettled(final LocalDate otherwise) {
            if (startDate > 0L) {
                return DayClose.toDate(startDate).plusDays(1);
            }
            return firstClosedDate > 0L ? DayClose.toDate(firstClosedDate) : otherwise;
        }
    }

    private final int shards;
    private final @Nullable Day[] days;
    private final Map<Long, int[]> answers = new HashMap<>();
    private @Nullable LongConsumer completion;

    /// Creates the view, every shard unknown.
    ///
    /// @param shardsArg how many shards
    public ShardDays(final int shardsArg) {
        this.shards = Math.max(1, shardsArg);
        this.days = new Day[shards];
    }

    /// Sets what is told when every shard has answered a close that is expected ([#expect]).
    ///
    /// @param listener told the close's id
    public synchronized void onComplete(final LongConsumer listener) {
        this.completion = listener;
    }

    @Override
    public void onDayClosed(final int shard, final MatchingEvent event) {
        LongConsumer done = null;
        long id = event.fillId();
        synchronized (this) {
            if (shard < 0 || shard >= shards) {
                return;
            }
            int outcome = event.execType();
            days[shard] = new Day(event.fillQuantity(),
                    outcome == DayClose.STARTED || outcome == DayClose.ALREADY_AT_START,
                    event.receiptTimestampNs(), event.orderId());
            int[] got = answers.get(id);
            if (got != null && got[shard] < 0) {
                got[shard] = outcome;
                if (complete(got)) {
                    done = completion;
                }
                notifyAll();
            }
        }
        if (done != null) {
            done.accept(id);
        }
    }

    /// Seeds a shard's state, at a gateway's start, from a replica's read-back.
    ///
    /// @param shard the shard
    /// @param day its state
    public synchronized void seed(final int shard, final Day day) {
        if (shard >= 0 && shard < shards && days[shard] == null) {
            days[shard] = day;
        }
    }

    /// Starts collecting the answers to a close.
    ///
    /// @param id the close's venue id
    public synchronized void expect(final long id) {
        int[] got = new int[shards];
        java.util.Arrays.fill(got, -1);
        answers.put(id, got);
    }

    /// Waits for every shard's answer to an expected close.
    ///
    /// @param id the close's venue id
    /// @param timeout how long to wait
    /// @return each shard's outcome, or `null` if a shard has not answered in time (the answers are still
    ///         collected; [#onComplete]'s listener is told when the last comes)
    public synchronized int @Nullable [] await(final long id, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        int[] got = answers.get(id);
        while (got != null && !complete(got)) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                return null;
            }
            try {
                wait(Math.max(1L, left / 1_000_000L));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return got == null ? null : got.clone();
    }

    /// Stops collecting the answers to a close.
    ///
    /// @param id the close's venue id
    /// @return each shard's outcome so far (-1 for none), or `null` if it was not expected
    public synchronized int @Nullable [] forget(final long id) {
        return answers.remove(id);
    }

    /// The shards that have not answered an expected close.
    ///
    /// @param id the close's venue id
    /// @return their numbers, as text
    public synchronized String missing(final long id) {
        int[] got = answers.get(id);
        StringBuilder text = new StringBuilder();
        for (int shard = 0; got != null && shard < got.length; shard++) {
            if (got[shard] < 0) {
                text.append(text.isEmpty() ? "" : ", ").append(shard);
            }
        }
        return text.toString();
    }

    /// T-0523 (ADR 061, section 3): the first date this log can settle: the latest of the shards' first settled
    /// dates (the trading day after a starting point, or the date of a first close). No cap: an old unsettled
    /// date is settled too (Codex's branch review of T-0523).
    ///
    /// @param upTo the latest date every shard has closed
    /// @return the date, or `null` if a shard is unknown or the date is after `upTo`
    public synchronized @Nullable LocalDate firstSettled(final LocalDate upTo) {
        LocalDate first = LocalDate.MIN;
        for (final Day day : days) {
            LocalDate own = day == null ? upTo.plusDays(1) : day.firstSettled(upTo);
            first = own.isAfter(first) ? own : first;
        }
        return first.isAfter(upTo) ? null : first;
    }

    /// T-0599: the first date this log can settle, up to the latest date every shard has closed.
    ///
    /// @return the date, or `null` while it is not known
    public synchronized @Nullable LocalDate firstSettled() {
        LocalDate upTo = closedByAll();
        return upTo == null ? null : firstSettled(upTo);
    }

    /// `C`: the latest date that every shard has closed, when every shard is known and none is only at
    /// a starting point.
    ///
    /// @return the date, or `null`
    public synchronized @Nullable LocalDate closedByAll() {
        long lowest = Long.MAX_VALUE;
        for (final Day day : days) {
            if (day == null || day.atStart() || day.closedDate() <= 0L) {
                return null;
            }
            lowest = Math.min(lowest, day.closedDate());
        }
        return DayClose.toDate(lowest);
    }

    /// Whether every shard is known to have closed a date (not as a starting point).
    ///
    /// @param date the date
    /// @return `true` if so
    public boolean closedByAll(final LocalDate date) {
        LocalDate all = closedByAll();
        return all != null && !all.isBefore(date);
    }

    /// Whether every shard is known to be at or past a date, a starting point included: the triggers send no
    /// close for such a date (a close would change nothing).
    ///
    /// @param date the date
    /// @return `true` if so
    public synchronized boolean reached(final LocalDate date) {
        long wanted = DayClose.toNumber(date);
        for (final Day day : days) {
            if (day == null || day.closedDate() < wanted) {
                return false;
            }
        }
        return true;
    }

    /// The lowest closed date among the known shards, for the timed task.
    ///
    /// @return the date, or `null` if a shard is unknown or none has a date
    public synchronized @Nullable LocalDate lowestKnown() {
        long lowest = Long.MAX_VALUE;
        for (final Day day : days) {
            if (day == null || day.closedDate() <= 0L) {
                return null;
            }
            lowest = Math.min(lowest, day.closedDate());
        }
        return DayClose.toDate(lowest);
    }

    /// The shards' states, as known.
    ///
    /// @return a copy, `null` for an unknown shard
    public synchronized @Nullable Day[] days() {
        return days.clone();
    }

    /// How many shards.
    ///
    /// @return the count
    public int shards() {
        return shards;
    }

    /// Forgets every shard's state and every expected close (the test reset between system tests).
    public synchronized void reset() {
        java.util.Arrays.fill(days, null);
        answers.clear();
    }

    private static boolean complete(final int[] got) {
        for (final int outcome : got) {
            if (outcome < 0) {
                return false;
            }
        }
        return true;
    }
}
