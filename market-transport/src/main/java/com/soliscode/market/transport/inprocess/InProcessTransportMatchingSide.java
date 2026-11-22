/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Transport;

/// Adapter that presents the matching-engine (consumer) view of an
/// `InProcessTransport`.
///
/// The `Transport` interface is session-oriented: `send(C)`
/// enqueues commands, `drain(Consumer E)` reads events. The matching
/// engine needs the inverse: drain commands and send events.
///
/// This adapter wraps the concrete `InProcessTransport` methods
/// (`drainCommands`, `sendEvent`, `pollCommand`) behind
/// the generic `Transport` interface using raw-typed delegation to
/// avoid generic cast issues at runtime.
///
/// @param <C> command type
/// @param <E> event type
public class InProcessTransportMatchingSide<C, E>
        implements Transport<C, E> {

    private final InProcessTransport<C, E> delegate;

    /// Creates a matching-side adapter for the given transport.
    ///
    /// @param delegateArg the underlying in-process transport
    public InProcessTransportMatchingSide(
            final InProcessTransport<C, E> delegateArg) {
        this.delegate = delegateArg;
    }

    /// Matching engine "send" = place event on event queue.
    /// At runtime the argument is a MatchingEvent routed back to session.
    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public boolean send(final C command) {
        // command is actually a MatchingEvent at the call site (type-erased)
        return ((InProcessTransport) delegate).sendEvent(command);
    }

    /// Matching engine "poll" = read next command from command queue.
    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public @Nullable E poll() {
        return (E) ((InProcessTransport) delegate).pollCommand();
    }

    /// Matching engine "drain" = drain commands from command queue.
    /// The handler receives MatchingCommand objects from the queue.
    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public int drain(final Consumer<E> handler, final int limit) {
        return ((InProcessTransport) delegate)
                .drainCommands((Consumer) handler, limit);
    }

    @Override
    public void close() {
        delegate.close();
    }
}
