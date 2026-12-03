/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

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
    }

    /// Dispatches a command to the appropriate shard(s).
    ///
    /// @param command the matching command to dispatch
    /// @return `true` if all target shards accepted the command;
    ///         `false` if any shard's queue was full
    public boolean dispatch(final MatchingCommand command) {
        int ct = command.commandType();
        boolean isBroadcast = ct == CommandType.CANCEL_ALL.wireValue()
                || ct == CommandType.KILL_SWITCH_SESSION.wireValue()
                || ct == CommandType.KILL_SWITCH_FIRM.wireValue()
                || ct == CommandType.KILL_SWITCH_ACCOUNT.wireValue();

        if (isBroadcast) {
            boolean allSent = true;
            for (final Transport<MatchingCommand, MatchingEvent> shard : shards) {
                if (!shard.send(command)) {
                    allSent = false;
                }
            }
            return allSent;
        }

        int instrumentId = command.instrumentId();
        int shardIndex = (instrumentId >= 0 && instrumentId < instrumentToShardMap.length)
                ? instrumentToShardMap[instrumentId]
                : 0;
        return shards[shardIndex].send(command);
    }

    /// T-0520: dispatches a new order's command with its client block, which a matching shard's
    /// log entry carries beside the command. The block is copied before this returns.
    ///
    /// @param command the new order's command
    /// @param block the order's client block
    /// @return `true` if the shard accepted the command
    public boolean dispatch(final MatchingCommand command, final ClientBlock block) {
        return shards[shardOf(command.instrumentId())].send(command, block);
    }

    /// T-0520: dispatches an order that entered suspended: it has no command, and its log entry is
    /// its client block alone.
    ///
    /// @param instrumentId the order's instrument
    /// @param block the order's client block
    /// @return `true` if the shard took the entry, or keeps none
    public boolean dispatchSuspended(final int instrumentId, final ClientBlock block) {
        return shards[shardOf(instrumentId)].sendSuspended(instrumentId, block);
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
