/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// T-0523: a matching transport over shards that answer a `CLOSE_DAY` as the shards do (ADR 061,
/// section 2): each keeps its closed date, closes every date up to the one named, and tells the
/// [ShardDays] its `DAY_CLOSED` at once. A shard that is down answers nothing until it is up again
/// ([#up]), when it applies what it was sent. Every command is recorded.
final class FakeShards implements Transport<MatchingCommand, MatchingEvent> {

    /// Every command sent.
    final ConcurrentLinkedQueue<MatchingCommand> commands = new ConcurrentLinkedQueue<>();
    /// Whether commands are taken.
    volatile boolean accept = true;
    private final ShardDays days;
    private final long[] closed;
    private final boolean[] atStart;
    private final long[] startDate;
    private final long[] firstClosed;
    private final boolean[] down;
    private final List<List<MatchingCommand>> missed = new ArrayList<>();

    FakeShards(final ShardDays daysArg) {
        this.days = daysArg;
        int n = daysArg.shards();
        closed = new long[n];
        atStart = new boolean[n];
        startDate = new long[n];
        firstClosed = new long[n];
        down = new boolean[n];
        for (int i = 0; i < n; i++) {
            missed.add(new ArrayList<>());
        }
    }

    /// Sets a shard's closed date, as if it had closed it before the process started.
    void closedBefore(final int shard, final LocalDate date) {
        closed[shard] = DayClose.toNumber(date);
        firstClosed[shard] = firstClosed[shard] == 0L ? closed[shard] : firstClosed[shard];
    }

    /// The shards' state of another instance (the same shards, seen by a new process).
    void copyStateFrom(final FakeShards other) {
        System.arraycopy(other.closed, 0, closed, 0, closed.length);
        System.arraycopy(other.atStart, 0, atStart, 0, atStart.length);
        System.arraycopy(other.startDate, 0, startDate, 0, startDate.length);
        System.arraycopy(other.firstClosed, 0, firstClosed, 0, firstClosed.length);
    }

    void down(final int shard) {
        down[shard] = true;
    }

    /// Brings a shard back: it applies what it was sent while down.
    void up(final int shard) {
        down[shard] = false;
        List<MatchingCommand> pending = new ArrayList<>(missed.get(shard));
        missed.get(shard).clear();
        for (final MatchingCommand command : pending) {
            apply(shard, command);
        }
    }

    long closedDate(final int shard) {
        return closed[shard];
    }

    List<MatchingCommand> ofType(final CommandType type) {
        return commands.stream().filter(c -> c.commandType() == type.wireValue()).toList();
    }

    @Override
    public boolean send(final MatchingCommand command) {
        if (!accept) {
            return false;
        }
        MutableMatchingCommand copy = new MutableMatchingCommand().commandType(command.commandType())
                .instrumentId(command.instrumentId()).price(command.price()).quantity(command.quantity())
                .displayQuantity(command.displayQuantity()).minQuantity(command.minQuantity())
                .orderId(command.orderId());
        commands.add(copy);
        if (command.commandType() == CommandType.CLOSE_DAY.wireValue()) {
            for (int shard = 0; shard < closed.length; shard++) {
                if (down[shard]) {
                    missed.get(shard).add(copy);
                } else {
                    apply(shard, copy);
                }
            }
        }
        return true;
    }

    private void apply(final int shard, final MatchingCommand command) {
        long date = command.price();
        long before = closed[shard];
        int outcome;
        if (date <= before) {
            outcome = atStart[shard] ? DayClose.ALREADY_AT_START : DayClose.ALREADY;
        } else if (command.quantity() == 1L && before == 0L) {
            closed[shard] = date;
            atStart[shard] = true;
            startDate[shard] = date;
            outcome = DayClose.STARTED;
        } else {
            closed[shard] = date;
            atStart[shard] = false;
            firstClosed[shard] = firstClosed[shard] == 0L ? date : firstClosed[shard];
            outcome = DayClose.CLOSED;
        }
        MutableMatchingEvent event = new MutableMatchingEvent();
        event.eventType(EventType.DAY_CLOSED.wireValue()).execType(outcome).fillPrice(date)
                .fillQuantity(closed[shard]).cumulativeQuantity(before).fillId(command.orderId())
                .receiptTimestampNs(startDate[shard]).orderId(firstClosed[shard]);
        days.onDayClosed(shard, event);
    }

    @Override
    public @Nullable MatchingEvent poll() {
        return null;
    }

    @Override
    public int drain(final Consumer<MatchingEvent> handler, final int limit) {
        return 0;
    }

    @Override
    public void close() {
    }

    /// Settlement as the run sees it: the dates it has a file for, and dates that fail.
    static final class FakeSettlement implements EndOfDayRun.Settlement {

        final TreeSet<LocalDate> files = new TreeSet<>();
        final List<LocalDate> settled = new ArrayList<>();
        final TreeSet<LocalDate> failing = new TreeSet<>();
        /// T-0599: how many times the sources were started, the run's caught-up callback, and a start that fails.
        int starts;
        Runnable caughtUp = () -> { };
        boolean startFails;

        @Override
        public void start(final Runnable caughtUpArg) {
            starts++;
            if (startFails) {
                throw new IllegalStateException("requires market.eod.replay-endpoint");
            }
            caughtUp = caughtUpArg;
        }

        @Override
        public void settle(final LocalDate businessDate, final LocalDate firstSettled) {
            if (failing.contains(businessDate)) {
                throw new IllegalStateException("no marker for " + businessDate);
            }
            if (files.add(businessDate)) {
                settled.add(businessDate);
            }
        }

        @Override
        public boolean isSettled(final LocalDate businessDate, final LocalDate firstSettled) {
            return files.contains(businessDate);
        }
    }
}
