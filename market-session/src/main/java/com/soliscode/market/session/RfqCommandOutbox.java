/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayDeque;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;

/// ADR 065 (T-0310, section 2): the commands to the RFQ engine that are never dropped for a full queue: a
/// session's logon or logoff, a risk answer, an instrument closed or opened, the end of day's cut. A
/// command the engine's queue has no room for is kept, and offered again at the next pass ([#flush]),
/// before any later one and in order; the sender never blocks on the queue.
///
/// One outbox for each sender, so that each sender's commands reach the engine in the order it sent them:
/// the order-entry library thread's session commands (while it holds any, a client's RFQ command from that
/// thread is refused "venue busy" rather than sent ahead of them, [#holdsKept]), the response poller's risk
/// answers, the venue's instrument and end-of-day commands. A sender that runs no loop of its own is
/// flushed by the response poller's.
///
/// Thread safety: [#send] and [#flush] may be called from any thread; they hold the outbox's lock only
/// while offering to the queue, which never blocks.
public final class RfqCommandOutbox {

    private final @Nullable Transport<RfqCommand, RfqEvent> transport;
    private final ArrayDeque<RfqCommand> kept = new ArrayDeque<>();
    private long keptCount;

    /// Creates an outbox to the engine's queue.
    ///
    /// @param transportArg the RFQ engine's inbound transport; `null` where RFQ is not wired, and then every
    ///     command is dropped
    public RfqCommandOutbox(final @Nullable Transport<RfqCommand, RfqEvent> transportArg) {
        this.transport = transportArg;
    }

    /// Sends a command, or keeps it when the queue is full or commands kept before it wait; the command
    /// object is kept as given, so it must not be changed after.
    ///
    /// @param command the command
    /// @return `false` only where RFQ is not wired (nothing is sent)
    public synchronized boolean send(final RfqCommand command) {
        Transport<RfqCommand, RfqEvent> t = transport;
        if (t == null) {
            return false;
        }
        if (!kept.isEmpty()) {
            flushLocked(t);
        }
        if (kept.isEmpty() && t.send(command)) {
            return true;
        }
        kept.addLast(command);
        keptCount++;
        return true;
    }

    /// Offers the kept commands again, in order, as far as the queue takes them.
    ///
    /// @return whether every kept command has gone
    public synchronized boolean flush() {
        Transport<RfqCommand, RfqEvent> t = transport;
        if (t == null || kept.isEmpty()) {
            return kept.isEmpty();
        }
        flushLocked(t);
        return kept.isEmpty();
    }

    private void flushLocked(final Transport<RfqCommand, RfqEvent> t) {
        RfqCommand next;
        while ((next = kept.peekFirst()) != null && t.send(next)) {
            kept.pollFirst();
        }
    }

    /// Whether commands are kept, waiting for room; offers them again first.
    ///
    /// @return `true` while any is kept
    public boolean holdsKept() {
        return !flush();
    }

    /// Whether RFQ is wired (there is a queue to send to).
    ///
    /// @return `true` when wired
    public boolean wired() {
        return transport != null;
    }

    /// How many commands have been kept for a full queue so far; for tests and monitoring.
    ///
    /// @return the count
    public synchronized long keptCount() {
        return keptCount;
    }

    /// How many commands are kept now.
    ///
    /// @return the count
    public synchronized int keptNow() {
        return kept.size();
    }
}
