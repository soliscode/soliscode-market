/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// An admin command sent from the admin layer to a target market process.
///
/// State-changing commands (types 1–9) are routed through the sequencer for
/// deterministic ordering. Read-only queries are dispatched directly.
public interface AdminCommand {

    /// Command type per `AdminCommandType` wire values.
    ///
    /// @return the wire value identifying the command type
    int commandType();

    /// Session identifier for session-scoped commands; 0 if not applicable.
    ///
    /// @return the session ID, or 0
    int sessionId();

    /// Instrument identifier; -1 = all instruments.
    ///
    /// @return the instrument ID, or -1 for all
    int instrumentId();

    /// Firm identifier; 0 if not applicable.
    ///
    /// @return the firm ID, or 0
    int firmId();

    /// Account identifier; 0 if not applicable.
    ///
    /// @return the account ID, or 0
    int accountId();

    /// Command-specific parameter (e.g. new state ordinal for state transitions).
    ///
    /// @return the command parameter value
    long parameter();

    /// Monotonically increasing correlation ID for response matching (Rule AD-9).
    ///
    /// @return the correlation ID
    long correlationId();

    /// Fill ID for bust/correction commands (Feature 022); 0 for all other command types.
    ///
    /// @return the fill ID, or 0
    default long fillId() {
        return 0;
    }

    /// Corrected fill price for CORRECT_TRADE (fixed-point x 10,000); 0 for bust or unchanged.
    ///
    /// @return the corrected price, or 0
    default long correctedPrice() {
        return 0;
    }

    /// Corrected fill quantity for CORRECT_TRADE; 0 for bust or unchanged.
    ///
    /// @return the corrected quantity, or 0
    default long correctedQty() {
        return 0;
    }

    /// Configuration key for UPDATE_CONFIG commands; empty string for all other types.
    ///
    /// @return the configuration key, or empty string
    default String configKey() {
        return "";
    }

    /// T-0192: the authenticated actor who issued the command (REST `X-Admin-Key` principal, FIX
    /// admin CompID, …), recorded on the `ADMIN_AUDIT` broadcast frame. `null` when unknown.
    ///
    /// @return the principal, or `null`
    default @Nullable Principal principal() {
        return null;
    }

    /// T-0192: the operator's reason for the command, recorded on the `ADMIN_AUDIT` broadcast frame;
    /// empty when none was given.
    ///
    /// @return the reason, never `null`
    default String reason() {
        return "";
    }
}
