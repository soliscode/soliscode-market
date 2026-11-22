/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;

/// ADR 048 (T-0306): Topology A's RFQ event journal, a ring in memory. Positions count from 1 in
/// each run. The engine's events are immutable, so the ring holds them as they are; T-0309: except a
/// best-execution event, whose event object and record the engine reuses, so the ring holds an
/// immutable copy of it ([RfqBestExecutionEvent]), the one allocation Topology A's relaxation of
/// constitution N-10 allows here. The writer
/// waits only when the slowest reader is a whole ring behind, so no event is ever dropped (ADR 045's
/// Topology A journal).
///
/// Thread safety: one writer at a time (append is synchronized); each reader on one thread.
public final class InMemoryRfqEventJournal implements RfqEventJournal {

    private static final Logger LOG = LoggerFactory.getLogger(InMemoryRfqEventJournal.class);
    private static final long WAIT_PARK_NANOS = TimeUnit.MICROSECONDS.toNanos(50);

    private final AtomicReferenceArray<@Nullable RfqEvent> slots;
    private final int mask;
    private final AtomicLong written = new AtomicLong();
    private final CopyOnWriteArrayList<Reader> readers = new CopyOnWriteArrayList<>();
    private final AtomicLong writerWaits = new AtomicLong();

    /// Creates a journal.
    ///
    /// @param capacity the ring's size, a power of two
    public InMemoryRfqEventJournal(final int capacity) {
        if (capacity <= 0 || Integer.bitCount(capacity) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two: " + capacity);
        }
        this.slots = new AtomicReferenceArray<>(capacity);
        this.mask = capacity - 1;
    }

    @Override
    public synchronized long append(final RfqEvent event) {
        long position = written.get() + 1;
        if (position - slowestRead() > slots.length()) {
            waitForReaders(position);
        }
        slots.set((int) (position - 1) & mask, kept(event));
        written.set(position); // publishes the slot to the readers
        return position;
    }

    /// T-0309: what the ring keeps of `event`: the event itself, or an immutable copy of a
    /// best-execution event the engine reuses.
    private static RfqEvent kept(final RfqEvent event) {
        if (event.eventType() != RfqEvent.BEST_EXECUTION || event instanceof RfqBestExecutionEvent) {
            return event;
        }
        RfqBestExecutionView record = event.bestExecution();
        if (record == null) {
            throw new IllegalArgumentException("a best-execution event without its record: RFQ " + event.rfqId());
        }
        return new RfqBestExecutionEvent(RfqBestExecution.copyOf(record));
    }

    @Override
    public synchronized RfqEventReader readerAfter(final long position) {
        long oldest = Math.max(0L, written.get() - slots.length());
        Reader reader = new Reader(Math.max(position, oldest));
        readers.add(reader);
        return reader;
    }

    /// How often the writer has waited for a reader; for tests and metrics.
    ///
    /// @return the number of waits
    public long writerWaits() {
        return writerWaits.get();
    }

    /// T-0307: the position of the last event written.
    @Override
    public long lastPosition() {
        return written.get();
    }

    private void waitForReaders(final long position) {
        long waits = writerWaits.incrementAndGet();
        if (waits == 1 || waits % 1024 == 0) {
            LOG.warn("RFQ event journal full: the RFQ engine waits for its slowest reader, a whole ring ({} events) "
                    + "behind ({} waits so far)", slots.length(), waits);
        }
        while (position - slowestRead() > slots.length()) {
            LockSupport.parkNanos(WAIT_PARK_NANOS);
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("RFQ event journal: interrupted while waiting for its reader");
            }
        }
    }

    private long slowestRead() {
        long slowest = written.get();
        for (final Reader reader : readers) {
            slowest = Math.min(slowest, reader.read);
        }
        return slowest;
    }

    private final class Reader implements RfqEventReader {
        private volatile long read;

        Reader(final long start) {
            this.read = start;
        }

        @Override
        public @Nullable RfqEvent poll() {
            long next = read + 1;
            if (next > written.get()) {
                return null;
            }
            RfqEvent event = slots.get((int) (next - 1) & mask);
            read = next;
            return event;
        }

        @Override
        public long position() {
            return read;
        }

        @Override
        public void close() {
            readers.remove(this);
        }
    }
}
