/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// The field used to detect self-matches.
public enum SelfMatchPreventionKey {
    /// Use `accountId` for self-match detection.
    ACCOUNT,
    /// Use `firmId` for self-match detection.
    FIRM
}
