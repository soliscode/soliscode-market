/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

import com.google.errorprone.annotations.Immutable;

/// Whether a catalog value is wired through to runtime behaviour
/// (`Implemented`) or merely declared in advance for a future feature
/// task (`Unimplemented`). Configs may enable an `Unimplemented` value;
/// doing so emits a startup WARN naming the owning task and rejects
/// inbound messages identically to the disabled path.
///
/// Status is data on the enum constant itself — there is one
/// `FeatureStatus` per enum value, fixed at compile time. Flipping an
/// `Unimplemented(taskId)` to `Implemented` is a one-line change in
/// the relevant `*Feature` enum.
///
/// See ADR 017 §6 (scope-c: advance-implement future gates) and
/// Feature 034 requirements R-03, R-10.
@Immutable
public sealed interface FeatureStatus permits FeatureStatus.Implemented,
                                                FeatureStatus.Unimplemented {

    /// The catalog value is wired through; the inbound gate accepts it
    /// when the operator's `market.features.*` config enables it.
    @Immutable
    record Implemented() implements FeatureStatus { }

    /// The catalog value is declared but not yet wired through to runtime
    /// behaviour. Enabling it in config emits a startup WARN naming
    /// `taskId` and rejects inbound messages with the canonical FIX
    /// reject code (the same path taken when the feature is disabled).
    ///
    /// @param taskId BOARD task that will land the implementation
    ///              (e.g. `"T-0029"`); must be non-blank
    @Immutable
    record Unimplemented(String taskId) implements FeatureStatus {
        /// Validates that `taskId` is non-blank.
        public Unimplemented {
            if (taskId == null || taskId.isBlank()) {
                throw new IllegalArgumentException("taskId required");
            }
        }
    }

    /// Returns the canonical [Implemented] singleton.
    ///
    /// The singleton lives in [ImplementedHolder] rather than on this
    /// interface to avoid an `ImmutableEnumChecker` / `ClassInitializationDeadlock`
    /// warning: initialising a static field on a parent interface to a fresh
    /// instance of a permitted subclass can deadlock under concurrent class
    /// loading. The holder pattern keeps the constructor call out of the
    /// interface's static initializer.
    ///
    /// @return the `Implemented` singleton
    static FeatureStatus implemented() {
        return ImplementedHolder.INSTANCE;
    }

    /// Returns a fresh [Unimplemented] for the given task ID.
    ///
    /// @param taskId BOARD task that will implement this feature
    /// @return an `Unimplemented` carrying `taskId`
    static FeatureStatus unimplemented(final String taskId) {
        return new Unimplemented(taskId);
    }

    /// True if this status is [Implemented].
    ///
    /// @return `true` for `Implemented`, `false` for `Unimplemented`
    default boolean isImplemented() {
        return this instanceof Implemented;
    }
}
