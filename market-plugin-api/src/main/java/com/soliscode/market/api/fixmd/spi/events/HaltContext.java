/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi.events;

/// Read-only view of the additional context attached to a security-state event when
/// dispatched as part of a halt or end-of-day cycle.
public interface HaltContext {

    /// Returns the FIX `SecurityTradingStatus (326)` value to emit.
    ///
    /// @return the trading-status character
    char securityTradingStatus();

    /// Returns the FIX `HaltReason (327)` code, or `-1` if unspecified.
    ///
    /// @return the halt reason code
    int haltReasonCode();
}
