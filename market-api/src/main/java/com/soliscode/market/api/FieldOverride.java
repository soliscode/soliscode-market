/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Three-state override wrapper for partial-update DTOs. Encodes the
/// distinction between "leave the field alone" and "clear the field" that
/// `@Nullable Optional<T>` previously expressed, without tripping ErrorProne's
/// `NullableOptional` check.
///
/// State map:
/// - `FieldOverride.keep()` → field unchanged
/// - `FieldOverride.clear()` → clear the override (revert to upstream default)
/// - `FieldOverride.set(value)` → set the override to `value`
///
/// Named `FieldOverride` (not `Override`) because `Override` would shadow
/// `java.lang.Override` within `com.soliscode.market.api`.
///
/// @param state discriminator: `KEEP`, `CLEAR`, or `SET`
/// @param value carried value when state is `SET`; `null` otherwise
/// @param <T>   value type
public record FieldOverride<T>(State state, @Nullable T value) {

    /// State discriminator.
    public enum State {
        /// Caller did not touch this field.
        KEEP,
        /// Caller asked to revert this field to its upstream default.
        CLEAR,
        /// Caller supplied a new value.
        SET
    }

    /// Returns the canonical "unchanged" instance.
    ///
    /// @param <T> value type
    /// @return a `FieldOverride` whose state is `KEEP`
    public static <T> FieldOverride<T> keep() {
        return new FieldOverride<>(State.KEEP, null);
    }

    /// Returns the canonical "clear the override" instance.
    ///
    /// @param <T> value type
    /// @return a `FieldOverride` whose state is `CLEAR`
    public static <T> FieldOverride<T> clear() {
        return new FieldOverride<>(State.CLEAR, null);
    }

    /// Returns a `FieldOverride` carrying the supplied value.
    ///
    /// @param value the new value; must not be null (use [#clear] to drop the override)
    /// @param <T>   value type
    /// @return a `FieldOverride` whose state is `SET`
    public static <T> FieldOverride<T> set(final T value) {
        if (value == null) {
            throw new IllegalArgumentException(
                    "FieldOverride.set requires non-null value; use clear() to drop the override");
        }
        return new FieldOverride<>(State.SET, value);
    }

    /// True when the caller did not touch this field.
    ///
    /// @return `true` for state `KEEP`
    public boolean isKeep() {
        return state == State.KEEP;
    }

    /// True when the caller asked to clear this field.
    ///
    /// @return `true` for state `CLEAR`
    public boolean isClear() {
        return state == State.CLEAR;
    }

    /// True when the caller supplied a new value.
    ///
    /// @return `true` for state `SET`
    public boolean isSet() {
        return state == State.SET;
    }
}
