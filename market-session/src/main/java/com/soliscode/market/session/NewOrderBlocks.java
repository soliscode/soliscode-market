/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.ClOrdIdWriter;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;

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
    /// The order whose command the block goes with (a new order's, or a replace's), or [#NO_ORDER].
    private long commandOrderId = NO_ORDER;
    /// The type of the command that the block goes with.
    private int commandType;
    /// T-0543: the number of the client's message that the order-entry thread is translating.
    private long clientSequence;
    /// T-0543: is told of a suspended order that was accepted, and of one that its client ended:
    /// the expiry monitor, which ends a suspended good-till-date order at its expiry.
    private Consumer<MutableOrderContext> suspendedAccepted = ctx -> { };
    private LongConsumer suspendedEnded = orderId -> { };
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

    /// T-0543: sets what follows suspended orders to their expiry.
    ///
    /// @param accepted is told of a suspended order whose entry was sent
    /// @param ended is told the id of a suspended order that its client's cancel ended
    public void suspendedExpiry(final Consumer<MutableOrderContext> accepted, final LongConsumer ended) {
        this.suspendedAccepted = accepted;
        this.suspendedEnded = ended;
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

    /// T-0543 (ADR 056, section 2): makes the block of a replace, replacing the last one: the order
    /// as the gateway's context holds it after the replace, with the replace's own `ClOrdID`.
    ///
    /// The block follows the context, not the command: a replace that names no peg field leaves the
    /// order's peg values as they are, and they are the block's. The account is the replace's, or
    /// else the order's. `ExecInst` as sent is the replace's own text, and only where a replace may
    /// change it; else the block has none, and its flags are the order's.
    ///
    /// @param order the order as the replace makes it
    /// @param original the order that the replace names, as it is before the replace
    /// @param request the replace
    /// @param senderCompId the sender
    /// @param execInstChanges whether a replace may change the order's `ExecInst`
    /// @return whether the block was made; `false` if it would be longer than an entry holds: the
    ///         caller refuses the replace before a check counts it, as a new order is refused
    boolean makeReplace(final OrderContext order, final MutableOrderContext original,
            final OeCancelReplaceView request, final String senderCompId, final boolean execInstChanges) {
        commandOrderId = NO_ORDER;
        if (!block.encode(ClientBlock.TYPE_REPLACE, order,
                request.hasAccount() ? request.account().toString() : original.account(), senderCompId,
                execInstChanges && request.hasExecInst() ? request.rawExecInst() : null)) {
            return false;
        }
        if (!request.hasPegPriceType() && !request.hasPegOffset() && !request.hasPegLimitPrice()) {
            // The order keeps its peg values: written into the block, with no second context made.
            block.peg(original.pegType(), original.pegOffset(), original.pegLimitPrice());
        }
        return true;
    }

    /// T-0543: the number of the client's message that the order-entry thread translates next. The
    /// entries of what it dispatches until the next message carry it. The front of each protocol
    /// sets it when a message arrives.
    ///
    /// @param sequence the client's sequence number, or 0 if the message has none
    public void clientSequence(final long sequence) {
        this.clientSequence = sequence;
    }

    /// T-0584: what the checks counted for an order, written into its block: the session's and the
    /// firm's values and the notional basis.
    private void counts(final long orderId, final int instrumentId, final PreTradeValidator checks,
            final boolean isReplace) {
        block.counted(checks.lastSessionCounted());
        block.firmCounts(checks.firmCountedOf(orderId), checks.restingCountedOf(orderId, isReplace),
                checks.notionalBasis(instrumentId));
    }

    /// As [#accepted(long, long)], with what the checks counted for the order (T-0584).
    ///
    /// @param orderId the order
    /// @param instrumentId its instrument
    /// @param checks the checks that accepted it
    void accepted(final long orderId, final int instrumentId, final PreTradeValidator checks) {
        counts(orderId, instrumentId, checks, false);
        commandOrderId = orderId;
        commandType = CommandType.NEW_ORDER.wireValue();
    }

    /// As [#acceptedReplace(long, long)], with what the checks counted for the order (T-0584).
    ///
    /// @param orderId the order
    /// @param instrumentId its instrument
    /// @param checks the checks that accepted the replace
    void acceptedReplace(final long orderId, final int instrumentId, final PreTradeValidator checks) {
        counts(orderId, instrumentId, checks, true);
        commandOrderId = orderId;
        commandType = CommandType.CANCEL_REPLACE.wireValue();
    }

    /// As [#sendSuspended(MutableOrderContext, long, RejectSink)], with what the checks counted for the
    /// order (T-0584).
    ///
    /// @param order the order's context
    /// @param checks the checks that accepted it
    /// @param rejects where the order's refusal goes if the entry cannot be sent
    /// @return as the other
    boolean sendSuspended(final MutableOrderContext order, final PreTradeValidator checks, final RejectSink rejects) {
        counts(order.orderId(), order.instrumentId(), checks, false);
        return send(order, rejects);
    }

    /// The order whose block was made last is accepted, and its command is about to be dispatched.
    ///
    /// @param orderId the order
    /// @param counted the value that the gateway's checks counted against the session's open
    ///        exposure for the order (T-0543); the checks run after the block is made
    void accepted(final long orderId, final long counted) {
        block.counted(counted);
        commandOrderId = orderId;
        commandType = CommandType.NEW_ORDER.wireValue();
    }

    /// T-0543: the replace whose block was made last is accepted, and its command is about to be
    /// dispatched.
    ///
    /// @param orderId the order
    /// @param counted the value that the gateway's checks counted for the order as replaced
    void acceptedReplace(final long orderId, final long counted) {
        block.counted(counted);
        commandOrderId = orderId;
        commandType = CommandType.CANCEL_REPLACE.wireValue();
    }

    /// Sends the entry of the suspended order whose block was made last. T-0543: the order is then
    /// followed to its expiry.
    ///
    /// @param order the order's context
    /// @param counted the value that the gateway's checks counted against the session's open
    ///        exposure for the order
    /// @param rejects where the order's refusal goes if the entry cannot be sent
    /// @return whether the entry was sent, or no dispatcher is set; if not, the order has been
    ///         dropped and refused
    boolean sendSuspended(final MutableOrderContext order, final long counted, final RejectSink rejects) {
        block.counted(counted);
        return send(order, rejects);
    }

    private boolean send(final MutableOrderContext order, final RejectSink rejects) {
        SessionDispatcher shards = dispatcher;
        Supplier<MatchingDispatchFailureHandler> handler = failures;
        if (shards == null || handler == null
                || shards.dispatchSuspended(order.instrumentId(), block, clientSequence)) {
            suspendedAccepted.accept(order);
            return true;
        }
        handler.get().onSuspendedDispatchFailure(order.orderId(), rejects);
        return false;
    }

    /// T-0543 (ADR 056, section 2): a client cancels a suspended order. Its end is sent as a log
    /// entry, once, with the cancel's own `ClOrdID`, which is a used one from then on; the engine
    /// never had the order, so no cancel goes to it. **Nothing of the order changes unless the entry
    /// is taken:** if the shard refuses it, the order keeps its `ClOrdID` and is not marked, so that
    /// the client's next cancel, which names the same order, sends the end. Once the entry is taken
    /// the order is marked as cancel-requested, takes the cancel's `ClOrdID`, and the sink is told;
    /// a later cancel of the same order sends no entry. The replies to the client are T-0496's.
    ///
    /// @param order the order's context
    /// @param cancelClOrdId the cancel's `ClOrdID`
    /// @param store the contexts, in which the order takes the cancel's `ClOrdID`
    /// @param rejects is told of the cancel
    /// @return whether the entry was taken, or none was due
    boolean endCancelled(final MutableOrderContext order, final String cancelClOrdId, final OrderContextStore store,
            final RejectSink rejects) {
        if (!order.isCancelRequested()) {
            SessionDispatcher shards = dispatcher;
            if (shards != null && !shards.dispatchSuspendedEnd(order.instrumentId(), order.orderId(),
                    Transport.END_CANCELLED, cancelClOrdId, clientSequence)) {
                return false;
            }
            order.setCancelRequested(true);
            suspendedEnded.accept(order.orderId());
        }
        store.updateClOrdId(order.orderId(), cancelClOrdId);
        rejects.onSuspendedCancel(order);
        return true;
    }

    /// T-0543 (ADR 056, section 3): gives a cancel's command the cancel's own `ClOrdID`, so that the
    /// shard's log and the cancel's reports carry it, as a replace's command carries the replace's.
    /// A command that cannot take one is left as it is.
    ///
    /// @param command the cancel's command
    /// @param cancelClOrdId the cancel's `ClOrdID`
    /// @return the command
    static MatchingCommand named(final MatchingCommand command, final String cancelClOrdId) {
        if (command instanceof ClOrdIdWriter writer) {
            writer.setClOrdId(cancelClOrdId);
        }
        return command;
    }

    /// Dispatches a command: with the block, if it is the command of the new order or of the
    /// replace accepted last. T-0543: with the number of the client's message.
    ///
    /// @param shards the dispatcher to the matching shards
    /// @param command the command
    /// @return whether every target shard accepted it
    boolean dispatch(final SessionDispatcher shards, final MatchingCommand command) {
        if (command.commandType() == commandType && command.orderId() == commandOrderId) {
            commandOrderId = NO_ORDER; // one command for one block
            return shards.dispatch(command, block, clientSequence);
        }
        return shards.dispatch(command, clientSequence);
    }
}
