/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import java.util.Queue;
import java.util.function.Consumer;

import org.jctools.queues.MpscArrayQueue;
import org.jctools.queues.SpscArrayQueue;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Transport;

/// In-process transport using JCTools lock-free queues. Used exclusively in Topology A.
/// No codec, no encoding — objects are passed by reference through the queue.
///
/// Thread safety:
///
///   - `send(C)`: thread-safe for multiple producers (MPSC) or single producer (SPSC),
///       determined at construction time by `QueueMode`.
///   - `poll()` / `drain()`: single consumer thread only.
///
/// @param <C> command type
/// @param <E> event type
public class InProcessTransport<C, E> implements Transport<C, E> {

    /// Queue implementation mode for the command (inbound) queue.
    public enum QueueMode {
        /// Multiple-producer, single-consumer queue.
        MPSC,
        /// Single-producer, single-consumer queue.
        SPSC
    }

    // inbound: producer → consumer
    private final Queue<C> commandQueue;
    // outbound: consumer → producer
    private final Queue<E> eventQueue;
    private volatile boolean closed;

    /// Creates an in-process transport with the given queue capacity and mode.
    ///
    /// @param capacity the queue capacity (must be a power of 2)
    /// @param commandMode MPSC or SPSC mode for the command queue
    public InProcessTransport(final int capacity, final QueueMode commandMode) {
        this.commandQueue = commandMode == QueueMode.MPSC
            ? new MpscArrayQueue<>(capacity)
            : new SpscArrayQueue<>(capacity);
        this.eventQueue = new SpscArrayQueue<>(capacity);
    }

    @Override
    public boolean send(final C command) {
        if (closed) {
            return false;
        }
        return commandQueue.offer(command);
    }

    @Override
    public @Nullable E poll() {
        if (closed) {
            return null;
        }
        return eventQueue.poll();
    }

    @Override
    public int drain(final Consumer<E> handler, final int limit) {
        if (closed) {
            return 0;
        }
        int count = 0;
        E event;
        while (count < limit && (event = eventQueue.poll())
            != null) {
            handler.accept(event);
            count++;
        }
        return count;
    }

    @Override
    public void close() {
        closed = true;
    }

    /// Consumer-side method: poll for inbound commands from the producer.
    ///
    /// @return the next command, or null if the queue is empty
    public @Nullable C pollCommand() {
        return commandQueue.poll();
    }

    /// Consumer-side method: drain inbound commands up to `limit`.
    ///
    /// @param handler the handler to invoke for each command
    /// @param limit maximum number of commands to drain
    /// @return the number of commands drained
    @SuppressWarnings({"unchecked", "rawtypes"})
    public int drainCommands(final Consumer handler, final int limit) {
        int count = 0;
        Object cmd;
        while (count < limit && (cmd = commandQueue.poll()) != null) {
            handler.accept(cmd);
            count++;
        }
        return count;
    }

    /// Consumer-side method: send an event back to the producer.
    ///
    /// @param event the event to enqueue
    /// @return true if the event was enqueued, false if full or closed
    public boolean sendEvent(final E event) {
        if (closed) {
            return false;
        }
        return eventQueue.offer(event);
    }

    /// Returns true if the transport has been closed.
    ///
    /// @return true if closed
    public boolean isClosed() {
        return closed;
    }
}
