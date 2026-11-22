/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

/// Factory for creating `InProcessTransport` instances with consistent configuration.
/// Centralises queue capacity defaults and mode selection.
public class InProcessTransportFactory {

    private final int queueCapacity;

    /// Creates a factory with the given queue capacity.
    ///
    /// @param queueCapacityArg the capacity for all created queues (must be a power of 2)
    public InProcessTransportFactory(final int queueCapacityArg) {
        if (Integer.bitCount(queueCapacityArg) != 1) {
            throw new IllegalArgumentException(
                "Queue capacity must be a power of 2, got: " + queueCapacityArg);
        }
        this.queueCapacity = queueCapacityArg;
    }

    /// Creates an MPSC transport (multiple session threads → one consumer).
    ///
    /// @param <C> command type
    /// @param <E> event type
    /// @return a new MPSC transport
    public <C, E> InProcessTransport<C, E> createMpsc() {
        return new InProcessTransport<>(queueCapacity, InProcessTransport.QueueMode.MPSC);
    }

    /// Creates an SPSC transport (one producer → one consumer).
    ///
    /// @param <C> command type
    /// @param <E> event type
    /// @return a new SPSC transport
    public <C, E> InProcessTransport<C, E> createSpsc() {
        return new InProcessTransport<>(queueCapacity, InProcessTransport.QueueMode.SPSC);
    }

    /// Returns the configured queue capacity.
    ///
    /// @return the queue capacity
    public int queueCapacity() {
        return queueCapacity;
    }
}
