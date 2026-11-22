/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Peg offset restriction policy. Feature 025.
public enum OffsetMode {
    /// No offset allowed; `pegOffset` must be zero.
    NO_OFFSET,
    /// Only non-negative offsets allowed.
    POSITIVE_ONLY,
    /// Positive or negative offsets allowed.
    ANY_OFFSET
}
