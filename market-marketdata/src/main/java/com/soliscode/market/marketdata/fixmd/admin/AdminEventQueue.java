/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.admin;

import org.agrona.concurrent.ManyToOneConcurrentArrayQueue;
import org.jspecify.annotations.Nullable;

/// Many-producer / single-consumer bounded queue draining [AdminEvent] records from
/// every [com.soliscode.market.marketdata.fixmd.SafePluginProxy] to the single
/// [AdminEventWriterThread].
///
/// Wraps Agrona's `ManyToOneConcurrentArrayQueue` so the rest of the F-038 codepath
/// sees a small, purpose-shaped API rather than the broader Agrona type. Both
/// `offer` and `poll` are allocation-free.
public final class AdminEventQueue {

    private final ManyToOneConcurrentArrayQueue<AdminEvent> queue;

    /// Creates a bounded MPSC queue backed by an Agrona array queue.
    ///
    /// @param capacity maximum number of queued events; must be positive
    public AdminEventQueue(final int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        this.queue = new ManyToOneConcurrentArrayQueue<>(capacity);
    }

    /// Adds an event to the queue. Returns `false` and adds nothing on overflow.
    ///
    /// @param event the event; non-null
    /// @return `true` if accepted; `false` on overflow
    public boolean offer(final AdminEvent event) {
        return queue.offer(event);
    }

    /// Removes and returns the next event, or `null` if the queue is empty.
    ///
    /// @return the next event, or `null`
    public @Nullable AdminEvent poll() {
        return queue.poll();
    }

    /// Returns the current number of queued events.
    ///
    /// @return the queue size
    public int size() { return queue.size(); }

    /// Returns the maximum number of events the queue can hold.
    ///
    /// @return the queue capacity
    public int capacity() { return queue.capacity(); }
}
