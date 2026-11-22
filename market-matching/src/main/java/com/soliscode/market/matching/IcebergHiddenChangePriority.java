/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// Governs time-priority behavior when a cancel/replace changes only the hidden reserve
/// (total qty change with display qty unchanged). Feature 023.
public enum IcebergHiddenChangePriority {
    /// Remove and re-insert at tail, losing queue position.
    RESET,
    /// Update in place, preserving queue position.
    PRESERVE
}
