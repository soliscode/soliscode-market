/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Thrown (wrapped in a `CompletableFuture.failedFuture`) when a
/// `SystemConfigService.set()` is rejected by the key's validator.
/// Carries the full `ValidationResult` so callers can surface the
/// machine-readable code and human message to clients.
public class ConfigValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /// The validation result carrying the machine-readable rejection code and reason.
    private final ValidationResult result;

    /// Creates a validation-rejection exception.
    ///
    /// @param keyName the dotted key name that was rejected
    /// @param resultArg the validation result carrying the rejection reason
    public ConfigValidationException(final String keyName, final ValidationResult resultArg) {
        super("Validation failed for " + keyName + ": "
                + (resultArg.reason() != null ? resultArg.reason() : "(no reason)"));
        this.result = resultArg;
    }

    /// Returns the validation result that triggered this rejection.
    ///
    /// @return the rejection result
    public ValidationResult result() {
        return result;
    }
}
