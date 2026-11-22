/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Validator for a configuration key's proposed new value.
///
/// Runs **at ingress** before the mutation command is appended to the
/// sequencer log. On rejection, the admin REST returns 4xx / admin FIX
/// returns business reject / admin JMX throws, and nothing lands on
/// the log. Replayed commands are trusted to have passed ingress
/// validation — they do NOT re-run the validator.
///
/// Cross-key invariants are handled by consulting the `ConfigSnapshot`:
/// a validator for `heartbeat-interval-seconds` can query the current
/// value of `ttl-seconds` and reject if the invariant
/// `heartbeat <= ttl/2` would be violated.
///
/// @param <T> the value type of the key this validator guards
@FunctionalInterface
public interface Validator<T> {

    /// Validates a proposed new value against the current configuration
    /// snapshot.
    ///
    /// @param newValue the proposed new value
    /// @param snapshot consistent read-only view of current config
    /// @return `ValidationResult.OK` on success, `ValidationResult.reject(code, reason)`
    ///         on failure
    ValidationResult validate(T newValue, ConfigSnapshot snapshot);

    /// Canonical no-op validator that always returns OK. Useful as the
    /// default for properties whose type alone is sufficient validation
    /// (e.g. a boolean flag).
    ///
    /// @param <T> the value type of the key the validator guards
    /// @return a validator that accepts every value
    static <T> Validator<T> alwaysValid() {
        return (v, s) -> ValidationResult.OK;
    }
}
