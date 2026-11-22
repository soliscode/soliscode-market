/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.function.Consumer;

import org.jctools.queues.MessagePassingQueue;

import com.soliscode.market.api.RfqCommand;

/// Drains `RfqCommand` messages from the inbound source.
///
/// The drain function is injected at construction time, decoupling the
/// consumer from the specific queue/transport implementation. In Topology A
/// the function delegates to `InProcessTransport.drainCommands`; in
/// Topology B/C it drains from a `MessagePassingQueue`.
///
/// Thread safety: single-reader on the RFQ consumer thread.
public class RfqCommandConsumer {

    /// Functional drain: given a handler and a limit, returns the count drained.
    @FunctionalInterface
    public interface DrainFunction {
        /// Drains up to `limit` commands, invoking `handler` for each.
        ///
        /// @param handler callback for each drained command
        /// @param limit maximum number of commands to drain
        /// @return the number of commands actually drained
        int drain(Consumer<RfqCommand> handler, int limit);
    }

    private final DrainFunction drainFunction;

    /// Creates a consumer backed by a custom drain function.
    ///
    /// @param drainFunctionArg the function that supplies commands
    public RfqCommandConsumer(final DrainFunction drainFunctionArg) {
        this.drainFunction = drainFunctionArg;
    }

    /// Convenience constructor for a JCTools `MessagePassingQueue`.
    ///
    /// @param queue the JCTools queue to drain from
    public RfqCommandConsumer(final MessagePassingQueue<RfqCommand> queue) {
        this((handler, limit) -> queue.drain(handler::accept, limit));
    }

    /// Drains up to `limit` commands, passing each to the handler.
    ///
    /// @param handler callback for each drained command
    /// @param limit maximum number of commands to drain
    /// @return the number of commands drained
    public int drain(final Consumer<RfqCommand> handler, final int limit) {
        return drainFunction.drain(handler, limit);
    }
}
