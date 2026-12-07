/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;

/// The acknowledgement of a venue-wide control command, one per command and shard: a
/// [EventType#KILL_SWITCH_ACK] for a `KILL_SWITCH_*` or `KILL_SWITCH_RELEASE` (T-0190), a
/// [EventType#BREACH_LEVEL_ACK] for a `BREACH_LEVEL` (T-0587, ADR 059). The field layout of each is
/// in [EventType]'s Javadoc. The matching engine writes it to the event log; on a matching cluster,
/// which has none, the clustered service writes it to the shard's output with session 0.
///
/// A mutable event, set again for each command, so that acknowledging allocates nothing. Thread
/// safety: one thread, the one applying the commands.
public final class ControlAck implements MatchingEvent {

    private int eventType;
    private long orderId;
    private int execType;
    private long fillPrice;
    private long fillQuantity;
    private long leavesQuantity;
    private long cumulativeQuantity;
    private long receiptTimestampNs;
    private long executionTimestampNs;
    private long fillId;

    /// Creates an acknowledgement with nothing set yet: [#set] sets it for a command.
    public ControlAck() {
        // fields start at 0
    }

    /// Whether a command type is acknowledged by a [ControlAck]: a kill switch, its release, a
    /// breach level or (T-0588) a breach level's release.
    ///
    /// @param commandType a [CommandType] wire value
    /// @return `true` if it is acknowledged
    public static boolean isAcknowledged(final int commandType) {
        return commandType == CommandType.KILL_SWITCH_SESSION.wireValue()
                || commandType == CommandType.KILL_SWITCH_FIRM.wireValue()
                || commandType == CommandType.KILL_SWITCH_ACCOUNT.wireValue()
                || commandType == CommandType.KILL_SWITCH_RELEASE.wireValue()
                || commandType == CommandType.BREACH_LEVEL.wireValue()
                || commandType == CommandType.BREACH_RELEASE.wireValue();
    }

    /// Sets this event to the acknowledgement of `command`.
    ///
    /// @param command the command applied
    /// @param seqNo its sequence number in the shard
    /// @param timestampNs when it was applied, from the matching clock
    /// @return `false`, leaving the event as it was, if the command has no acknowledgement: it is
    ///         not one of [#isAcknowledged]'s, or it is a release without a valid scope
    public boolean set(final MatchingCommand command, final long seqNo, final long timestampNs) {
        int commandType = command.commandType();
        long executionField = timestampNs;
        if (commandType == CommandType.BREACH_RELEASE.wireValue()) {
            clear(EventType.BREACH_RELEASE_ACK, command.firmId()); // T-0588 (ADR 060, section 4)
            execType = command.side();
        } else if (commandType == CommandType.BREACH_LEVEL.wireValue()) {
            clear(EventType.BREACH_LEVEL_ACK, command.firmId());
            execType = command.side();
            fillPrice = command.orderType();
            fillQuantity = command.quantity();
            cumulativeQuantity = command.stopPrice();
            receiptTimestampNs = command.price();
            fillId = command.minQuantity();
            executionField = command.orderId(); // T-0588: the last release it reflects, not a time
        } else {
            KillSwitchScope scope = killSwitchScope(command);
            if (scope == null) {
                return false;
            }
            int targetId = switch (scope) {
                case SESSION -> command.sessionId();
                case FIRM -> command.firmId();
                case ACCOUNT -> command.accountId();
            };
            clear(EventType.KILL_SWITCH_ACK, targetId);
            execType = scope.wireValue();
            fillPrice = commandType == CommandType.KILL_SWITCH_RELEASE.wireValue() ? 0L : 1L;
            fillId = command.orderId(); // T-0523 (ADR 061, section 1): the venue command id
        }
        leavesQuantity = seqNo;
        executionTimestampNs = executionField;
        return true;
    }

    private static @Nullable KillSwitchScope killSwitchScope(final MatchingCommand command) {
        int commandType = command.commandType();
        if (commandType == CommandType.KILL_SWITCH_SESSION.wireValue()) {
            return KillSwitchScope.SESSION;
        } else if (commandType == CommandType.KILL_SWITCH_FIRM.wireValue()) {
            return KillSwitchScope.FIRM;
        } else if (commandType == CommandType.KILL_SWITCH_ACCOUNT.wireValue()) {
            return KillSwitchScope.ACCOUNT;
        } else if (commandType == CommandType.KILL_SWITCH_RELEASE.wireValue()) {
            return KillSwitchScope.fromWireValue(command.quantity());
        }
        return null;
    }

    private void clear(final EventType type, final int targetId) {
        eventType = type.wireValue();
        orderId = targetId & 0xFFFF_FFFFL;
        execType = 0;
        fillPrice = 0L;
        fillQuantity = 0L;
        cumulativeQuantity = 0L;
        receiptTimestampNs = 0L;
        fillId = 0L;
    }

    @Override
    public int eventType() {
        return eventType;
    }

    @Override
    public long orderId() {
        return orderId;
    }

    @Override
    public int execType() {
        return execType;
    }

    @Override
    public long fillPrice() {
        return fillPrice;
    }

    @Override
    public long fillQuantity() {
        return fillQuantity;
    }

    @Override
    public long leavesQuantity() {
        return leavesQuantity;
    }

    @Override
    public long cumulativeQuantity() {
        return cumulativeQuantity;
    }

    @Override
    public long eventSeqNo() {
        return 0L;
    }

    @Override
    public long receiptTimestampNs() {
        return receiptTimestampNs;
    }

    @Override
    public long executionTimestampNs() {
        return executionTimestampNs;
    }

    @Override
    public String clOrdId() {
        return "";
    }

    @Override
    public long fillId() {
        return fillId;
    }
}
