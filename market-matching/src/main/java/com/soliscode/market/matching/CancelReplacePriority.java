package com.soliscode.market.matching;

/// Priority behavior on cancel/replace when only the quantity decreases.
public enum CancelReplacePriority {
    /// Preserve time priority when quantity decreases.
    PRESERVE_ON_DECREASE,
    /// Always lose time priority on cancel/replace.
    ALWAYS_RESET
}
