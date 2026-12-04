/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;

/// Routes encoded `MatchingCommand`s to the correct sequencer `Transport` endpoint
/// by `instrumentId`.
///
/// Broadcast commands (`CancelAll`, `KillSwitch*`) are sent to all shards.
/// Other commands are routed to the shard determined by `instrumentId`.
///
/// Backpressure: if `Transport.send()` returns `false` (queue full), the caller
/// must handle the rejection.
///
/// Thread safety: single session thread (T1) per dispatcher instance. The underlying
/// `Transport` implementations may be MPSC but this class does not add synchronization.
public final class SessionDispatcher {

    private final Transport<MatchingCommand, MatchingEvent>[] shards;
    /// Maps instrumentId -> shard index. Pre-populated at startup.
    private final int[] instrumentToShardMap;
    /// T-0543: each transport once, in the order of its first slot.
    private final List<Transport<MatchingCommand, MatchingEvent>> transports;

    /// Creates a dispatcher for the given shard array.
    ///
    /// @param shardsArg the sequencer transport endpoints
    /// @param instrumentToShardMapArg maps instrumentId to shard index
    @SuppressWarnings("unchecked")
    public SessionDispatcher(
            final Transport<MatchingCommand, MatchingEvent>[] shardsArg,
            final int[] instrumentToShardMapArg) {
        this.shards = shardsArg;
        this.instrumentToShardMap = instrumentToShardMapArg;
        Set<Transport<MatchingCommand, MatchingEvent>> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
        this.transports = new ArrayList<>();
        for (final Transport<MatchingCommand, MatchingEvent> shard : shardsArg) {
            if (distinct.add(shard)) {
                transports.add(shard);
            }
        }
    }

    /// Dispatches a command to the appropriate shard(s).
    ///
    /// @param command the matching command to dispatch
    /// @return `true` if all target shards accepted the command;
    ///         `false` if any shard's queue was full
    public boolean dispatch(final MatchingCommand command) {
        return dispatch(command, 0L);
    }

    /// T-0543 (ADR 056, section 2): as [#dispatch(MatchingCommand)], with the number of the client's
    /// message that the command came from, which a matching shard's log entry carries.
    ///
    /// @param command the matching command to dispatch
    /// @param clientSequence the client's sequence number, or 0 for a command that the gateway made
    /// @return `true` if all target shards accepted the command
    public boolean dispatch(final MatchingCommand command, final long clientSequence) {
        int ct = command.commandType();
        boolean isBroadcast = ct == CommandType.CANCEL_ALL.wireValue()
                || ct == CommandType.KILL_SWITCH_SESSION.wireValue()
                || ct == CommandType.KILL_SWITCH_FIRM.wireValue()
                || ct == CommandType.KILL_SWITCH_ACCOUNT.wireValue();

        if (isBroadcast) {
            boolean allSent = true;
            for (final Transport<MatchingCommand, MatchingEvent> shard : shards) {
                if (!shard.send(command, clientSequence)) {
                    allSent = false;
                }
            }
            return allSent;
        }

        int instrumentId = command.instrumentId();
        int shardIndex = (instrumentId >= 0 && instrumentId < instrumentToShardMap.length)
                ? instrumentToShardMap[instrumentId]
                : 0;
        return shards[shardIndex].send(command, clientSequence);
    }

    /// T-0520: dispatches a new order's command with its client block, which a matching shard's
    /// log entry carries beside the command. The block is copied before this returns.
    ///
    /// @param command the new order's command
    /// @param block the order's client block
    /// @return `true` if the shard accepted the command
    public boolean dispatch(final MatchingCommand command, final ClientBlock block) {
        return dispatch(command, block, 0L);
    }

    /// T-0543: as [#dispatch(MatchingCommand, ClientBlock)], with the number of the client's
    /// message. A replace's command has a block too.
    ///
    /// @param command the new order's or the replace's command
    /// @param block the order's client block
    /// @param clientSequence the client's sequence number, or 0
    /// @return `true` if the shard accepted the command
    public boolean dispatch(final MatchingCommand command, final ClientBlock block, final long clientSequence) {
        return shards[shardOf(command.instrumentId())].send(command, block, clientSequence);
    }

    /// T-0520: dispatches an order that entered suspended: it has no command, and its log entry is
    /// its client block alone.
    ///
    /// @param instrumentId the order's instrument
    /// @param block the order's client block
    /// @return `true` if the shard took the entry, or keeps none
    public boolean dispatchSuspended(final int instrumentId, final ClientBlock block) {
        return dispatchSuspended(instrumentId, block, 0L);
    }

    /// T-0543: as [#dispatchSuspended(int, ClientBlock)], with the number of the client's message.
    ///
    /// @param instrumentId the order's instrument
    /// @param block the order's client block
    /// @param clientSequence the client's sequence number, or 0
    /// @return `true` if the shard took the entry, or keeps none
    public boolean dispatchSuspended(final int instrumentId, final ClientBlock block, final long clientSequence) {
        return shards[shardOf(instrumentId)].sendSuspended(instrumentId, block, clientSequence);
    }

    /// T-0543 (ADR 056, section 2): dispatches the end of a suspended order, which the matching
    /// engine never had: a log entry of its own in the order's shard.
    ///
    /// @param instrumentId the order's instrument
    /// @param orderId the order
    /// @param reason [Transport#END_EXPIRED] or [Transport#END_CANCELLED]
    /// @param clOrdId the `ClOrdID` of the client's cancel, or empty for an expiry
    /// @param clientSequence the number of the client's cancel, or 0 for an expiry
    /// @return `true` if the shard took the entry, or keeps none
    public boolean dispatchSuspendedEnd(final int instrumentId, final long orderId, final int reason,
            final CharSequence clOrdId, final long clientSequence) {
        return shards[shardOf(instrumentId)].sendSuspendedEnd(instrumentId, orderId, reason, clOrdId,
                clientSequence);
    }

    /// T-0543 (ADR 056, section 2): dispatches a session's logon or logoff, a log entry in every
    /// matching shard. Each transport is given it once, though it may serve several slots: a
    /// transport to a matching cluster sends it to each of its shards itself.
    ///
    /// @param logon `true` for a logon, `false` for a logoff
    /// @param sessionNumber the session's number in this gateway's commands
    /// @param senderCompId the session's `SenderCompID`
    /// @param clientSequence the number of the client's Logon or Logout, or 0
    /// @return `true` if every transport took the entry, or keeps none
    public boolean dispatchSession(final boolean logon, final int sessionNumber, final CharSequence senderCompId,
            final long clientSequence) {
        boolean allSent = true;
        for (final Transport<MatchingCommand, MatchingEvent> transport : transports) {
            if (!transport.sendSession(logon, sessionNumber, senderCompId, clientSequence)) {
                allSent = false;
            }
        }
        return allSent;
    }

    private int shardOf(final int instrumentId) {
        return instrumentId >= 0 && instrumentId < instrumentToShardMap.length
                ? instrumentToShardMap[instrumentId]
                : 0;
    }

    /// Returns the number of sequencer shards.
    /// @return the shard count
    public int shardCount() {
        return shards.length;
    }
}
