/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Discriminator for MatchingCommand subtypes. The SBE schema field at byte offset 0 is named
/// `commandType`; the SBE message envelope uses `templateId` as the schema-level
/// message discriminator. Within the message payload the byte-0 discriminator field is
/// `commandType`.
public enum CommandType {
    /// Submit a new order.
    NEW_ORDER(1),
    /// Cancel an existing order.
    CANCEL(2),
    /// Cancel and replace an existing order with new parameters.
    CANCEL_REPLACE(3),
    /// Cancel all orders for a session or instrument.
    CANCEL_ALL(4),
    /// Instrument state transition (Feature 016).
    STATE_TRANSITION(5),
    /// Kill switch: cancel all orders and block entry for a session (Feature 020).
    KILL_SWITCH_SESSION(6),
    /// Kill switch: cancel all orders and block entry for a firm (Feature 020).
    KILL_SWITCH_FIRM(7),
    /// Kill switch: cancel all orders and block entry for an account (Feature 020).
    KILL_SWITCH_ACCOUNT(8),
    /// T-0523 (ADR 061, section 2): the close of a business date, a venue command for every shard.
    /// `price` is the date (`yyyymmdd`), `quantity` 1 for a start (a shard that has never closed a
    /// date takes it as its starting point and cancels nothing) and 0 otherwise, `orderId` the venue
    /// command id ([VenueCommandIds], 0 for none). A shard closes every date up to the one named that
    /// it has not closed, cancelling its Day orders once, keeps the date in its state, and answers with
    /// one [EventType#DAY_CLOSED] whatever it did ([DayClose]).
    CLOSE_DAY(9),
    /// Test-only: reset all state to initial, gated by config.
    RESET(10),
    /// Cancel all DAY orders across all sessions (Feature 029).
    CANCEL_ALL_DAY(11),
    /// Kill-switch release (T-0190): the unblock of a session / firm / account kill switch,
    /// sequenced so the release is in the command log and acknowledged on the event log.
    /// `quantity` carries the `KillSwitchScope` wire value; the target id is in the field
    /// matching the scope (`sessionId`, `firmId` or `accountId`).
    KILL_SWITCH_RELEASE(12),
    /// T-0587 (ADR 059, section 3): the breach levels of one firm-wide limit of one firm, as its
    /// deciding gateway has them. It adds no field to the command; the fields carry:
    ///
    ///   - `firmId`: the firm
    ///   - `side`: the limit, a [BreachLimit] wire value
    ///   - `quantity`: the limit's bit set, one bit for each active level of the list it indexes
    ///   - `orderType`: the limit's own action, a [BreachAction] wire value (the strongest of its
    ///     active levels)
    ///   - `minQuantity`: the digest of the list the bits index
    ///   - `stopPrice`: the throttle's gap in nanoseconds (0 if none)
    ///   - `price`: the highest limit under which an active `operator` level of the limit was set
    ///   - `orderId`: T-0588 (ADR 060, section 4): the shard-0 record number of the last
    ///     [#BREACH_RELEASE] its decider has applied for the firm and limit (0 if none)
    ///
    /// Venue-wide: it reaches every instrument of every shard. When the action
    /// [cancels][BreachAction#isCancelling()], each instrument cancels the firm's orders, as a
    /// firm's kill switch does; otherwise no order changes. The matching layer keeps no state of
    /// it, and acknowledges it once per shard with an [EventType#BREACH_LEVEL_ACK].
    BREACH_LEVEL(13),
    /// T-0588 (ADR 060, section 4): an operator's release of one firm-wide limit's `operator`
    /// levels of one firm, on a matching cluster, sent by any gateway to shard 0 for the deciding
    /// replica, which applies it. It adds no field to the command: `firmId` the firm, `side` the
    /// limit (a [BreachLimit] wire value), `instrumentId` -1. The engine does nothing with it; the
    /// clustered service echoes it as an [EventType#BREACH_RELEASE_ACK] and keeps nothing.
    BREACH_RELEASE(14);

    private final int wireValue;

    CommandType(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this command type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
