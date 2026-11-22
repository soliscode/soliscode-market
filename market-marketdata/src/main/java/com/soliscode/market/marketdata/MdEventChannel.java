/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.jctools.queues.SpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;

/// Single SPSC channel carrying **all five** matching-event types from the
/// matching-dispatch thread to the [MdEventPump] thread in exact emission
/// order (ADR-033 / T-0143).
///
/// **Producer side (matching-dispatch thread).** Two entry points, both
/// allocation-free:
///
///   - [#bookChangedTransport()] / [#bookDeltaTransport()] — `Transport`
///     facades that `InstrumentProcessor`'s existing emission code calls
///     via `send(...)`. A successful send transfers ownership of the
///     pooled buffer into the channel; a failed send (channel full)
///     returns `false` so the caller's existing release-and-rollback
///     logic runs unchanged.
///   - [#producer()] — a `MatchingEventListener` for the trade /
///     security-state / system-event bridges (`InstrumentProcessor`'s
///     listener slot). These callbacks are `void`; on channel overflow
///     the event is dropped, [#droppedEvents()] is incremented, and a
///     rate-limited WARN is logged (see ADR-033 backpressure policy).
///     The book-event callbacks on the producer are deliberate no-ops —
///     book events travel via the transport facades with ownership
///     transfer, never through the call-scoped listener flyweights.
///
/// **Consumer side (pump thread).** [#poll()] dequeues envelopes;
/// [#release(MdEvent)] returns them to the free list after fan-out.
///
/// **Sizing.** In-flight book events are bounded by the matching-layer
/// buffer pools, so a capacity of `bookChangedPoolSize + deltaPoolSize +
/// headroom` guarantees the channel itself never rejects a book event —
/// only pool exhaustion can skip one, exactly as before T-0143.
///
/// Thread safety: strictly one producer thread (matching dispatch) and
/// one consumer thread (pump). Multi-shard deployments share the single
/// channel exactly as they shared the pre-T-0143 SPSC buffer queues —
/// the one-matching-thread (`market.matching.thread-count=1`) deployment
/// shape is the supported configuration for both.
public final class MdEventChannel {

    private static final Logger LOG = LoggerFactory.getLogger(MdEventChannel.class);

    /// Log at most one overflow WARN per this many drops.
    private static final long DROP_LOG_INTERVAL = 1024;

    private final SpscArrayQueue<MdEvent> queue;
    private final SpscArrayQueue<MdEvent> freeList;
    private final AtomicLong droppedEvents = new AtomicLong();
    private final ProducerListener producerListener = new ProducerListener();
    private final BookTransport<BookChanged> bookChangedTransport;
    private final BookTransport<BookDelta> bookDeltaTransport;

    /// Creates a channel with the given capacity; all envelopes are
    /// pre-allocated.
    ///
    /// @param capacity queue and envelope-pool capacity
    public MdEventChannel(final int capacity) {
        this.queue = new SpscArrayQueue<>(capacity);
        this.freeList = new SpscArrayQueue<>(capacity);
        for (int i = 0; i < capacity; i++) {
            freeList.offer(new MdEvent());
        }
        this.bookChangedTransport = new BookTransport<>(/*deltaArg=*/false);
        this.bookDeltaTransport = new BookTransport<>(/*deltaArg=*/true);
    }

    /// Returns the `Transport` facade for `BookChanged` snapshot buffers.
    /// `send` transfers buffer ownership into the channel; `false` means
    /// the caller keeps ownership (release + roll back, as today).
    ///
    /// @return the snapshot transport facade
    public Transport<BookChanged, BookChanged> bookChangedTransport() {
        return bookChangedTransport;
    }

    /// Returns the `Transport` facade for `BookDelta` buffers.
    ///
    /// @return the delta transport facade
    public Transport<BookDelta, BookDelta> bookDeltaTransport() {
        return bookDeltaTransport;
    }

    /// Returns the producer-side listener for the trade / security-state /
    /// system-event bridges (`InstrumentProcessor`'s listener slot).
    ///
    /// @return the producer listener
    public MatchingEventListener producer() {
        return producerListener;
    }

    /// Dequeues the next envelope, or null when the channel is empty.
    /// Pump thread only.
    ///
    /// @return the next envelope or null
    public @Nullable MdEvent poll() {
        return queue.poll();
    }

    /// Returns an envelope to the free list after fan-out. Pump thread only.
    ///
    /// @param event the envelope to recycle
    public void release(final MdEvent event) {
        event.clear();
        freeList.offer(event);
    }

    /// Returns the count of primitive events dropped on channel overflow.
    ///
    /// @return dropped-event count
    public long droppedEvents() {
        return droppedEvents.get();
    }

    private @Nullable MdEvent claim() {
        return freeList.poll();
    }

    private void recordDrop() {
        long drops = droppedEvents.incrementAndGet();
        if (drops == 1 || drops % DROP_LOG_INTERVAL == 0) {
            LOG.warn("MD event channel overflow — {} events dropped so far", drops);
        }
    }

    /// `Transport` facade enqueueing book events with ownership transfer.
    private final class BookTransport<T> implements Transport<T, T> {

        private final boolean delta;

        BookTransport(final boolean deltaArg) {
            this.delta = deltaArg;
        }

        @Override
        public boolean send(final T buffer) {
            MdEvent event = claim();
            if (event == null) {
                return false;
            }
            if (delta) {
                event.setBookDelta(((BookDelta) buffer).instrumentId(), buffer);
            } else {
                event.setBookChanged(((BookChanged) buffer).instrumentId(), buffer);
            }
            if (!queue.offer(event)) {
                release(event);
                return false;
            }
            return true;
        }

        @Override
        public @Nullable T poll() {
            return null; // consume via MdEventChannel.poll()
        }

        @Override
        public int drain(final Consumer<T> handler, final int limit) {
            return 0; // consume via MdEventChannel.poll()
        }

        @Override
        public void close() {
            // channel lifetime is owned by the application context
        }
    }

    /// Producer-side listener for the primitive event types.
    private final class ProducerListener implements MatchingEventListener {

        @Override
        public void onTrade(final int instrumentId, final long tradeId,
                            final long price, final long quantity,
                            final boolean aggressorIsBuy, final long executionTimeNanos) {
            MdEvent event = claim();
            if (event == null) {
                recordDrop();
                return;
            }
            event.setTrade(instrumentId, tradeId, price, quantity,
                    aggressorIsBuy, executionTimeNanos);
            if (!queue.offer(event)) {
                release(event);
                recordDrop();
            }
        }

        @Override
        public void onSecurityState(final int instrumentId, final TradingState state,
                                    final int reasonCode, final long eventTimeNanos) {
            MdEvent event = claim();
            if (event == null) {
                recordDrop();
                return;
            }
            event.setSecurityState(instrumentId, state, reasonCode, eventTimeNanos);
            if (!queue.offer(event)) {
                release(event);
                recordDrop();
            }
        }

        @Override
        public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
            MdEvent event = claim();
            if (event == null) {
                recordDrop();
                return;
            }
            event.setSystemEvent(eventCode, eventTimeNanos);
            if (!queue.offer(event)) {
                release(event);
                recordDrop();
            }
        }

        // onBookChanged / onBookDelta deliberately inherit the no-op
        // defaults: book events enter via the transport facades with
        // ownership transfer (see class javadoc).
    }
}
