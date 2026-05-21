package com.soliscode.market.matching;

/// Governs time-priority behavior when a cancel/replace changes the display clip quantity. Feature 023.
public enum IcebergDisplayChangePriority {
    /// Remove and re-insert at tail, losing queue position.
    RESET,
    /// Update in place, preserving queue position.
    PRESERVE
}
