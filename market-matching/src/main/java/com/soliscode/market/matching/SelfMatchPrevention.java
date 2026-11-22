/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// Self-match prevention mode. Controls what happens when an aggressive order would
/// fill against a resting order from the same key (account or firm).
public enum SelfMatchPrevention {
    /// No SMP -- self-matches are permitted.
    NONE,
    /// Cancel the resting order on self-match.
    CANCEL_RESTING,
    /// Cancel the aggressive order on self-match.
    CANCEL_AGGRESSIVE,
    /// Cancel both orders on self-match.
    CANCEL_BOTH
}
