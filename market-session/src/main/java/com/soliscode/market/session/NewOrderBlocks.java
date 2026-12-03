/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.features.ExecInstFlags;

/// T-0520 (ADR 054; ADR 041, "The client block in the log entry"): the client block of the new
/// order that the translator is accepting, and its way to the matching shard.
///
/// The block is the order as the gateway accepted it. A new order's command is dispatched with it,
/// and a matching cluster's log entry carries both. An order that enters suspended has no command:
/// its entry is the block alone. A block is never cut: an order whose block would be longer than an
/// entry holds is refused before a check counts it, and before anything is stored or sent.
///
/// Thread safety: the order-entry thread, which translates an order and dispatches its command
/// before it reads the next. There is one block for every order: a transport copies it before its
/// send returns. A command of another thread (an expiry's cancel) is never a new order, and
/// [#dispatch] reads nothing of the block for it.
public final class NewOrderBlocks {

    /// The text of the refusal of an order whose block does not fit.
    static final String TOO_LONG_TEXT = "Order's text fields are too long together: with its other fields an order "
            + "holds at most " + ClientBlock.MAX_LENGTH + " bytes";

    /// No order id: the block goes with no command.
    private static final long NO_ORDER = Long.MIN_VALUE;

    private final ClientBlock block = new ClientBlock();
    /// The new order whose command the block goes with, or [#NO_ORDER].
    private long commandOrderId = NO_ORDER;
    private @Nullable SessionDispatcher dispatcher;
    private @Nullable Supplier<MatchingDispatchFailureHandler> failures;

    /// Creates the holder. Until [#via] names a dispatcher, a suspended order is only in the
    /// session layer, as before T-0520.
    public NewOrderBlocks() {
    }

    /// Sets where a suspended order's entry goes, and what drops and refuses the order if the entry
    /// cannot be sent.
    ///
    /// @param dispatcherArg the dispatcher to the matching shards
    /// @param failuresArg gives the handler of a failed dispatch
    public void via(final SessionDispatcher dispatcherArg, final Supplier<MatchingDispatchFailureHandler> failuresArg) {
        this.dispatcher = dispatcherArg;
        this.failures = failuresArg;
    }

    /// Makes the block of a new order, replacing the last one.
    ///
    /// @param order the order
    /// @param account the account as sent, or `null`
    /// @param senderCompId the sender
    /// @param execInstText `ExecInst` as sent, or `null`
    /// @return whether the block was made; `false` if it would be longer than an entry holds
    boolean make(final OrderContext order, final @Nullable String account, final String senderCompId,
            final @Nullable CharSequence execInstText) {
        commandOrderId = NO_ORDER;
        boolean suspended = (order.execInst() & ExecInstFlags.SUSPEND) != 0;
        return block.encode(suspended ? ClientBlock.TYPE_SUSPENDED : ClientBlock.TYPE_ORDER, order, account,
                senderCompId, execInstText);
    }

    /// The order whose block was made last is accepted, and its command is about to be dispatched.
    ///
    /// @param orderId the order
    void accepted(final long orderId) {
        commandOrderId = orderId;
    }

    /// Sends the entry of the suspended order whose block was made last.
    ///
    /// @param order the order
    /// @param rejects where the order's refusal goes if the entry cannot be sent
    /// @return whether the entry was sent, or no dispatcher is set; if not, the order has been
    ///         dropped and refused
    boolean sendSuspended(final OrderContext order, final RejectSink rejects) {
        SessionDispatcher shards = dispatcher;
        Supplier<MatchingDispatchFailureHandler> handler = failures;
        if (shards == null || handler == null || shards.dispatchSuspended(order.instrumentId(), block)) {
            return true;
        }
        handler.get().onSuspendedDispatchFailure(order.orderId(), rejects);
        return false;
    }

    /// Dispatches a command: with the block, if it is the command of the new order accepted last.
    ///
    /// @param shards the dispatcher to the matching shards
    /// @param command the command
    /// @return whether every target shard accepted it
    boolean dispatch(final SessionDispatcher shards, final MatchingCommand command) {
        if (command.commandType() == CommandType.NEW_ORDER.wireValue() && command.orderId() == commandOrderId) {
            return shards.dispatch(command, block);
        }
        return shards.dispatch(command);
    }
}
