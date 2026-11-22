/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.EventJournal;
import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.MatchingEvent;

/// ADR 045 — The event journal of a process without an event log (Topology A): a ring of
/// pre-allocated event slots, written by the matching engine, each reader at a position of its own.
///
/// An appended event is copied into the next slot. A slot a reader has been handed is the
/// reader's until its next `poll()`, so the writer may reuse a slot only once every reader has
/// moved past it. The writer therefore waits (parks) when the slowest reader is a whole ring
/// behind: the one case where matching waits for a reader. It is counted ([#writerWaits]) and
/// logged the first time and then every 1,024 waits. With no reader, the writer never waits.
///
/// Positions start at 1; a reader opened at position `p` reads the events after `p` that the
/// ring still holds, or from the oldest it holds.
///
/// Thread safety: `append` is synchronized (the matching thread, and an administrative bust or
/// correction from another thread); each reader is used by one thread.
public final class InMemoryEventJournal implements EventJournal {

    private static final Logger LOG = LoggerFactory.getLogger(InMemoryEventJournal.class);
    private static final long WAIT_PARK_NANOS = TimeUnit.MICROSECONDS.toNanos(50);

    private final MutableMatchingEvent[] slots;
    private final int mask;
    /// The number of events written; the position of the last one.
    private final AtomicLong written = new AtomicLong();
    private final CopyOnWriteArrayList<Reader> readers = new CopyOnWriteArrayList<>();
    private final AtomicLong writerWaits = new AtomicLong();

    /// Creates the journal.
    ///
    /// @param capacity the number of event slots (a power of two)
    public InMemoryEventJournal(final int capacity) {
        if (capacity <= 0 || Integer.bitCount(capacity) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two: " + capacity);
        }
        this.slots = new MutableMatchingEvent[capacity];
        for (int i = 0; i < capacity; i++) {
            slots[i] = new MutableMatchingEvent();
        }
        this.mask = capacity - 1;
    }

    @Override
    public synchronized long append(final MatchingEvent event) {
        long position = written.get() + 1;
        if (position - slowestReleased() > slots.length) {
            waitForReaders(position);
        }
        slots[(int) (position - 1) & mask].copyFrom(event);
        written.set(position); // publishes the slot to the readers
        return position;
    }

    private void waitForReaders(final long position) {
        long waits = writerWaits.incrementAndGet();
        if (waits == 1 || waits % 1024 == 0) {
            LOG.warn("Event journal full: matching waits for its slowest reader, a whole ring ({} events) behind "
                    + "({} waits so far)", slots.length, waits);
        }
        while (position - slowestReleased() > slots.length) {
            LockSupport.parkNanos(WAIT_PARK_NANOS);
        }
    }

    private long slowestReleased() {
        long slowest = written.get();
        for (final Reader reader : readers) {
            slowest = Math.min(slowest, reader.released);
        }
        return slowest;
    }

    /// Opens a reader that reads the events after `position`.
    ///
    /// @param position the position to read after (0 for the first event the ring holds)
    /// @return the reader
    public synchronized EventLogTailer reader(final long position) {
        long oldest = Math.max(0L, written.get() - slots.length);
        Reader reader = new Reader(Math.max(position, oldest));
        readers.add(reader);
        return reader;
    }

    /// The times the writer has waited for a reader.
    ///
    /// @return the count
    public long writerWaits() {
        return writerWaits.get();
    }

    /// The position of the last event written.
    ///
    /// @return the position, 0 before the first
    public long tail() {
        return written.get();
    }

    /// A reader: the events after its position, in order, each once.
    private final class Reader implements EventLogTailer {
        /// The position of the last event this reader has finished with (its slot is free).
        private volatile long released;
        /// The position of the last event handed out.
        private long position;

        Reader(final long start) {
            this.released = start;
            this.position = start;
        }

        @Override
        public @Nullable MatchingEvent poll() {
            released = position; // the event handed out last time is done with
            if (position >= written.get()) {
                return null;
            }
            position++;
            return slots[(int) (position - 1) & mask];
        }

        @Override
        public long currentPosition() {
            return position;
        }

        @Override
        public long tailPosition() {
            return written.get();
        }

        @Override
        public void close() {
            readers.remove(this);
        }
    }
}
