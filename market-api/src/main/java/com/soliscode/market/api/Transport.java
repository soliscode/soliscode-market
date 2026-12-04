/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

/// Bidirectional transport channel between two layers.
///
/// `C` is the command type flowing from producer to consumer
/// (e.g. `MatchingCommand` from session to matching).
/// `E` is the event type flowing from consumer back to producer
/// (e.g. `MatchingEvent` from matching to session).
///
/// Thread safety: implementations must document their threading contract.
/// `send()` may be called from multiple threads (MPSC) or a single thread (SPSC)
/// depending on the transport instance. `poll()` is always called from a single
/// consumer thread.
///
/// @param <C> the command type flowing from producer to consumer
/// @param <E> the event type flowing from consumer back to producer
public interface Transport<C, E> extends AutoCloseable {

    /// T-0543 (ADR 056, section 2): a suspended order's end: its expiry.
    int END_EXPIRED = 1;
    /// T-0543: a suspended order's end: its client's cancel.
    int END_CANCELLED = 2;

    /// Sends a command to the consumer side.
    ///
    /// Backpressure: if the underlying buffer is full, this method returns `false`.
    /// The caller must handle the rejection (e.g. reject the order, retry, or log).
    /// This method never blocks.
    ///
    /// @param command the command to send; must not be null
    ///
    /// @return `true` if the command was enqueued; `false` if the buffer is full
    boolean send(C command);

    /// Sends a new order's command with its client block (T-0520, ADR 054): the order as the
    /// gateway accepted it, which a matching shard's log entry carries beside the command.
    ///
    /// The default sends the command and drops the block: a transport that is not a matching
    /// cluster's has no log entry to put it in. A transport that keeps the block copies its bytes
    /// before this method returns, so the caller reuses one block for every order.
    ///
    /// @param command the command to send; must not be null
    /// @param block the order's block
    ///
    /// @return `true` if the command was enqueued; `false` if the buffer is full
    default boolean send(final C command, final ClientBlock block) {
        return send(command);
    }

    /// Sends an order that entered suspended (T-0520): it has no command, and its log entry is its
    /// client block alone. The matching engine never sees it.
    ///
    /// The default does nothing and returns `true`: without a matching cluster a suspended order
    /// is only in the session layer, as before T-0520.
    ///
    /// @param instrumentId the order's instrument, which chooses the shard
    /// @param block the order's block
    ///
    /// @return `true` if the entry was enqueued, or the transport keeps none; `false` if the
    ///         transport is closed
    default boolean sendSuspended(final int instrumentId, final ClientBlock block) {
        return true;
    }

    /// T-0543 (ADR 056, section 2): as [#send(Object)], with the number of the client's message
    /// that the command came from, which a matching shard's log entry carries. The default drops
    /// the number.
    ///
    /// @param command the command to send; must not be null
    /// @param clientSequence the client's sequence number, or 0 for a command that the sender made
    ///        itself
    ///
    /// @return `true` if the command was enqueued; `false` if the buffer is full
    default boolean send(final C command, final long clientSequence) {
        return send(command);
    }

    /// T-0543: as [#send(Object, ClientBlock)], with the number of the client's message. A
    /// replace's command has a block too: the order as it is after the replace.
    ///
    /// @param command the command to send; must not be null
    /// @param block the order's block
    /// @param clientSequence the client's sequence number, or 0
    ///
    /// @return `true` if the command was enqueued; `false` if the buffer is full
    default boolean send(final C command, final ClientBlock block, final long clientSequence) {
        return send(command, block);
    }

    /// T-0543: as [#sendSuspended(int, ClientBlock)], with the number of the client's message.
    ///
    /// @param instrumentId the order's instrument, which chooses the shard
    /// @param block the order's block
    /// @param clientSequence the client's sequence number, or 0
    ///
    /// @return `true` if the entry was enqueued, or the transport keeps none; `false` if the
    ///         transport is closed
    default boolean sendSuspended(final int instrumentId, final ClientBlock block, final long clientSequence) {
        return sendSuspended(instrumentId, block);
    }

    /// T-0543 (ADR 056, section 2): the end of a suspended order, which the matching engine never
    /// had: a log entry of its own, in the shard that holds the order's entry.
    ///
    /// The default does nothing and returns `true`: without a matching cluster no log holds the
    /// order.
    ///
    /// @param instrumentId the order's instrument, which chooses the shard
    /// @param orderId the order
    /// @param reason [#END_EXPIRED] or [#END_CANCELLED]
    /// @param clOrdId the `ClOrdID` of the client's cancel, or empty for an expiry
    /// @param clientSequence the number of the client's cancel, or 0 for an expiry
    ///
    /// @return `true` if the entry was enqueued, or the transport keeps none; `false` if the
    ///         transport is closed
    default boolean sendSuspendedEnd(final int instrumentId, final long orderId, final int reason,
            final CharSequence clOrdId, final long clientSequence) {
        return true;
    }

    /// T-0543 (ADR 056, section 2): a session's logon or logoff, a log entry in every matching
    /// shard.
    ///
    /// The default does nothing and returns `true`.
    ///
    /// @param logon `true` for a logon, `false` for a logoff
    /// @param sessionNumber the session's number in this sender's commands
    /// @param senderCompId the session's `SenderCompID`
    /// @param clientSequence the number of the client's Logon or Logout, or 0
    ///
    /// @return `true` if every shard's entry was enqueued, or the transport keeps none; `false` if
    ///         the transport is closed
    default boolean sendSession(final boolean logon, final int sessionNumber, final CharSequence senderCompId,
            final long clientSequence) {
        return true;
    }

    /// Polls for the next available event from the consumer side.
    ///
    /// Non-blocking. Returns `null` if no event is available.
    ///
    /// @return the next event, or `null` if the queue is empty
    @Nullable E poll();

    /// Drains up to `limit` events from the consumer side, passing each to the handler.
    ///
    /// More efficient than repeated `poll()` calls for batch processing.
    /// Returns the number of events drained (0 to `limit`).
    ///
    /// @param handler callback invoked for each drained event; must not be null
    /// @param limit maximum number of events to drain in this call
    ///
    /// @return the number of events drained
    int drain(Consumer<E> handler, int limit);

    /// Closes this transport and releases any associated resources.
    ///
    /// After `close()`, `send()` returns `false` and
    /// `poll()` returns `null`. Idempotent. Overrides
    /// `AutoCloseable.close()` with a narrower (no-throws) signature so
    /// transport instances can be used with try-with-resources.
    @Override
    void close();
}
