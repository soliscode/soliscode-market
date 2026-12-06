/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Discriminator for admin commands sent from the admin layer to target processes. Feature 021.
///
/// Each constant declares its own routing flags (sequenced, stateMutating, killSwitch)
/// rather than deriving them from wire-value ranges.
public enum AdminCommandType {
    /// Halt trading on an instrument. Sequenced, state-mutating.
    HALT_INSTRUMENT(1, true, true, false),
    /// Resume trading on an instrument from halted state.
    RESUME_INSTRUMENT(2, true, true, false),
    /// Resume trading on an instrument via auction uncrossing.
    RESUME_INSTRUMENT_AUCTION(3, true, true, false),
    /// Suspend an instrument (no new orders accepted).
    SUSPEND_INSTRUMENT(4, true, true, false),
    /// Unsuspend a previously suspended instrument.
    UNSUSPEND_INSTRUMENT(5, true, true, false),
    /// Trigger an intraday auction on an instrument.
    TRIGGER_INTRADAY_AUCTION(6, true, true, false),

    /// Kill switch: cancel all orders for a session. Sequenced, state-mutating.
    KILL_SWITCH_SESSION(7, true, true, true),
    /// Kill switch: cancel all orders for a firm. Sequenced, state-mutating.
    KILL_SWITCH_FIRM(8, true, true, true),
    /// Kill switch: cancel all orders for an account. Sequenced, state-mutating.
    KILL_SWITCH_ACCOUNT(9, true, true, true),

    /// Suspend a participant session (session-layer direct).
    SUSPEND_PARTICIPANT(10, false, true, false),
    /// Unsuspend a participant session (session-layer direct).
    UNSUSPEND_PARTICIPANT(11, false, true, false),

    /// Block a target (session-layer direct).
    BLOCK_TARGET(12, false, true, false),
    /// Unblock a target (session-layer direct).
    UNBLOCK_TARGET(13, false, true, false),

    /// Query blocked targets via the sequencer.
    QUERY_BLOCKED(14, false, false, false),

    /// Open the market-wide trading gate. Session-layer direct, not sequenced
    /// through the matching engine. Applied by `session-active` consumers by
    /// calling `MarketStateManager.open()` — flips the boolean that
    /// `PreTradeValidator` consults before accepting orders.
    ///
    /// T-0091 Phase C: previously the trading scheduler called
    /// `marketStateManager.open()` directly in the session-active JVM. Under
    /// role decomposition the scheduler lives in `admin-active` and publishes
    /// this command via `AdminBroadcastChannel`; session-active subscribes
    /// and applies the effect locally. Production paths converge: scheduled
    /// opens and any future operator-driven opens look identical downstream.
    MARKET_STATE_OPEN(15, false, true, false),

    /// Close the market-wide trading gate. Symmetric counterpart of
    /// `MARKET_STATE_OPEN` — applied by calling `MarketStateManager.close()`.
    MARKET_STATE_CLOSE(16, false, true, false),

    /// Query the current state of an instrument. Read-only.
    QUERY_INSTRUMENT_STATE(20, false, false, false),
    /// Query the order book for an instrument. Read-only.
    QUERY_INSTRUMENT_BOOK(21, false, false, false),
    /// Query the state of all instruments. Read-only.
    QUERY_ALL_INSTRUMENTS(22, false, false, false),
    /// Query all active sessions. Read-only.
    QUERY_ALL_SESSIONS(23, false, false, false),
    /// Query detail for a specific session. Read-only.
    QUERY_SESSION_DETAIL(24, false, false, false),
    /// Query participant information. Read-only.
    QUERY_PARTICIPANT(25, false, false, false),
    /// Query system health status. Read-only.
    QUERY_SYSTEM_HEALTH(26, false, false, false),

    /// Bust (cancel) a previously executed trade. Feature 022.
    BUST_TRADE(30, true, true, false),
    /// Correct the price or quantity of a previously executed trade. Feature 022.
    CORRECT_TRADE(31, true, true, false),

    /// Update a runtime configuration key/value pair. Sequenced, state-mutating.
    /// Legacy long-only path (pre-Feature 031). Retained for backwards-compat
    /// with callers that still use `ConfigProvider` wire format.
    UPDATE_CONFIG(40, true, true, false),

    /// Update a typed `ConfigKey<?>` via the Feature 031 admin broadcast
    /// channel. Carries dotted-path keyName, typeTag, and value bytes.
    /// Sequenced, state-mutating. See
    /// [ADR 015](../../../../../../../../docs/system-design/system/decisions/015-config-service.md).
    UPDATE_CONFIG_TYPED(41, true, true, false),

    /// Reset a typed `ConfigKey<?>` to its default value (removes any
    /// runtime override). Sequenced, state-mutating.
    RESET_CONFIG_TYPED(42, true, true, false),

    // --- Feature 031 Phase 3b — MembershipService firm + account commands ---
    //
    // Wire contract for 50..56: each record carries exactly one
    // `ENTITY_JSON` entry. `keyName` is the entity id as a decimal string
    // (firmId for 50..53, accountId for 54..56). `valueBytes` is the
    // Jackson-serialized post-state entity — `Firm` for firm commands,
    // `Account` for account commands. Carrying the full post-state entity
    // (not the partial update DTO) lets replay consumers apply with a
    // straight map-put plus pre/post listener fan-out using the
    // pre-existing map entry as "previous".

    /// Create a new firm. Entity payload is the new `Firm`.
    CREATE_FIRM(50, true, true, false),

    /// Apply an update to an existing firm. Entity payload is the post-update
    /// `Firm`.
    UPDATE_FIRM(51, true, true, false),

    /// Suspend a firm. Entity payload is the post-suspension `Firm`
    /// (with `suspended=true`).
    SUSPEND_FIRM(52, true, true, false),

    /// Resume a previously suspended firm. Entity payload is the post-resume
    /// `Firm` (with `suspended=false`).
    RESUME_FIRM(53, true, true, false),

    /// Create a new account. Entity payload is the new `Account`.
    CREATE_ACCOUNT(54, true, true, false),

    /// Apply an update to an existing account. Entity payload is the
    /// post-update `Account`.
    UPDATE_ACCOUNT(55, true, true, false),

    /// Close an account. Entity payload is the post-close `Account`
    /// (with `closed=true`).
    CLOSE_ACCOUNT(56, true, true, false),

    // --- Feature 031 Phase 4.1 — MembershipService session commands ---
    //
    // Same wire contract as firm / account commands (50..56): each record
    // carries exactly one `ENTITY_JSON` entry whose `keyName` is the
    // session's `targetCompId` and whose `valueBytes` is the
    // Jackson-serialized post-state `Session` record. Removal is a soft
    // delete — `Session.removed` flips to true, and the record is still
    // carried on the wire so replay consumers update their registries.

    /// Add a new session. Entity payload is the new `Session`.
    ADD_SESSION(57, true, true, false),

    /// Apply an update to an existing session. Entity payload is the
    /// post-update `Session`.
    UPDATE_SESSION(58, true, true, false),

    /// Soft-remove a session. Entity payload is the post-removal `Session`
    /// (with `removed=true`).
    REMOVE_SESSION(59, true, true, false),

    // --- Feature 031 Phase 5 — InstrumentService CRUD + halt/resume ---
    //
    // Wire contract for 60..65: each record carries exactly one
    // `ENTITY_JSON` entry. `keyName` is the instrumentId as a decimal
    // string. `valueBytes` is the Jackson-serialized post-state `Instrument`.
    // Not sequenced — these go direct to AdminBroadcastChannel and are not
    // routed through the matching sequencer. Distinct from the matching-layer
    // instrument commands (wire 1..6) which are sequenced through
    // TradingScheduler and affect InstrumentStateStore TradingState.

    /// Create a new instrument. Entity payload is the new `Instrument`.
    CREATE_INSTRUMENT(60, false, true, false),

    /// Apply a config update to an existing instrument. Entity payload is
    /// the post-update `Instrument`.
    UPDATE_INSTRUMENT(61, false, true, false),

    /// Halt an instrument at the service layer (Instrument.halted=true).
    /// Distinct from HALT_INSTRUMENT (wire 1) which sequences through the
    /// matching engine and affects TradingState.
    HALT_INSTRUMENT_SERVICE(62, false, true, false),

    /// Resume an instrument at the service layer (Instrument.halted=false).
    RESUME_INSTRUMENT_SERVICE(63, false, true, false),

    /// Suspend an instrument at the service layer (Instrument.suspended=true).
    SUSPEND_INSTRUMENT_SERVICE(64, false, true, false),

    /// Unsuspend an instrument at the service layer.
    UNSUSPEND_INSTRUMENT_SERVICE(65, false, true, false),

    // --- Feature 033 — InstrumentGroupService ---
    //
    // Wire contract for 66..68: each AdminBroadcastFrame record carries
    // one ENTITY_JSON entry. keyName = groupId. valueBytes =
    // Jackson-serialized post-state InstrumentGroup (CREATE / UPDATE) or
    // empty (DELETE). Reassignment uses the existing UPDATE_INSTRUMENT(61)
    // command — the post-state Instrument carries the new groupId.

    /// Create a new instrument group. Entity payload is the new `InstrumentGroup`.
    CREATE_INSTRUMENT_GROUP(66, false, true, false),

    /// Apply an update to an existing instrument group. Entity payload is
    /// the post-update `InstrumentGroup`.
    UPDATE_INSTRUMENT_GROUP(67, false, true, false),

    /// Delete an instrument group. Entity payload is the pre-deletion
    /// `InstrumentGroup` (carried so replay consumers fire listeners with
    /// the correct entity).
    DELETE_INSTRUMENT_GROUP(68, false, true, false),

    /// T-0161 (Feature 039): venue-wide test-state reset. Broadcast (not
    /// sequenced) on the `AdminBroadcastChannel` by the primary's
    /// `TestResetService.resetAll()` so non-primary processes (relay /
    /// standby) reset their local state between system tests too — the
    /// wire-level counterpart of the in-process bean. Gated by
    /// `market.testing.reset-enabled`; inert in production. Carries a single
    /// marker entry (consumers key off the command type, not the payload).
    RESET_VENUE_STATE(69, false, true, false),

    /// T-0192: audit record of an admin mutation routed through `AdminCommandRouter` (halt, resume,
    /// suspend, auctions, kill switches and their release, participant suspension, trade bust and
    /// correction), which otherwise leaves no record of who issued it and why. Broadcast-only (never
    /// routed); the frame carries the principal and reason in its header and the original command's
    /// type, target and outcome as entries. Consumers other than the audit trail ignore it.
    ADMIN_AUDIT(70, false, false, false),

    /// T-0238 (ADR-040 decision 5): run the venue's end of day for a business date. `parameter`
    /// carries the date as `YYYYMMDD`, or 0 for the latest trading day that has ended. Not
    /// sequenced: it is applied by the end-of-day run in the session layer's process, which is
    /// idempotent per business date and sends the sequenced commands (`CANCEL_ALL_DAY`, the
    /// transitions to `PRE_OPEN`) itself.
    END_OF_DAY(71, false, true, false),

    /// T-0587 (ADR 059, section 4): an operator's release of a firm's breach levels of one limit.
    /// `firmId` carries the firm and `parameter` the limit ([BreachLimit#wireValue]). Not sequenced:
    /// it is served by the deciding gateway alone (gateway 1 on a matching cluster, the one session
    /// process elsewhere), which clears every `operator` level of that firm and limit and then sends
    /// the new state to every shard; any other gateway refuses it with a text that names the decider.
    BREACH_RELEASE(72, false, true, false);

    private final int wireValue;
    private final boolean sequenced;
    private final boolean stateMutating;
    private final boolean killSwitch;

    AdminCommandType(final int wireValueArg, final boolean sequencedArg,
                     final boolean stateMutatingArg, final boolean killSwitchArg) {
        this.wireValue = wireValueArg;
        this.sequenced = sequencedArg;
        this.stateMutating = stateMutatingArg;
        this.killSwitch = killSwitchArg;
    }

    /// Returns the SBE wire value for this command type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }

    /// Returns true for commands that are sequenced through the matching layer.
    ///
    /// @return `true` if sequenced
    public boolean isSequenced() {
        return sequenced;
    }

    /// Returns true for state-mutating commands that require a fencing token check.
    ///
    /// @return `true` if state-mutating
    public boolean isStateMutating() {
        return stateMutating;
    }

    /// Returns true for rate-limited commands.
    ///
    /// @return `true` if rate-limited
    public boolean isRateLimited() {
        return stateMutating;
    }

    /// Returns true for kill-switch commands.
    ///
    /// @return `true` if a kill-switch command
    public boolean isKillSwitch() {
        return killSwitch;
    }
}
