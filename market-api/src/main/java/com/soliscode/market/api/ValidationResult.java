/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Outcome of a `Validator.validate(...)` call on a proposed configuration
/// change. `valid=true` means the proposed value passes all checks;
/// `valid=false` carries a `reason` suitable for logging, audit, and
/// surfacing back to the admin REST / FIX caller.
///
/// @param valid true if the proposed value passes validation
/// @param code machine-readable rejection code (null on success)
/// @param reason human-readable message (null on success)
public record ValidationResult(
        boolean valid,
        @Nullable String code,
        @Nullable String reason
) {

    /// Canonical OK result — no allocation on the happy path when
    /// validators return this constant.
    public static final ValidationResult OK =
            new ValidationResult(true, null, null);

    /// Returns a validator failure result with the given code and
    /// human-readable reason.
    ///
    /// @param code machine-readable code (e.g. `OUT_OF_RANGE`, `CROSS_KEY_INVARIANT`)
    /// @param reason human-readable explanation
    /// @return a failed validation result
    public static ValidationResult reject(final String code, final String reason) {
        return new ValidationResult(false, code, reason);
    }
}
