/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import java.util.function.Consumer;

import org.jctools.queues.SpscArrayQueue;

import com.soliscode.market.api.Transport;

/// Adapts a JCTools `SpscArrayQueue` to the `Transport` interface.
/// Used for off-path queues (matching → market data, matching → audit) in
/// Topology A where the queue is pre-created as a Spring bean.
///
/// @param <T> the element type (e.g., `BookChangedBuffer`)
public class SpscQueueTransport<T> implements Transport<T, T> {

    private final SpscArrayQueue<T> queue;

    /// Creates a transport backed by the given SPSC queue.
    ///
    /// @param queueArg the pre-created SPSC queue
    public SpscQueueTransport(final SpscArrayQueue<T> queueArg) {
        this.queue = queueArg;
    }

    @Override
    public boolean send(final T command) {
        return queue.offer(command);
    }

    @Override
    public T poll() {
        return queue.poll();
    }

    @Override
    public int drain(final Consumer<T> handler, final int limit) {
        int count = 0;
        T item;
        while (count < limit && (item = queue.poll()) != null) {
            handler.accept(item);
            count++;
        }
        return count;
    }

    @Override
    public void close() {
        // SpscArrayQueue has no close — just clear
        queue.clear();
    }
}
