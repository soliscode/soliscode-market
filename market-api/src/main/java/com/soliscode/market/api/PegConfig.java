/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Set;

/// Immutable configuration for the peg order feature (Feature 025).
public final class PegConfig {

    /// Disabled-by-default sentinel used before Spring wiring completes.
    public static final PegConfig DISABLED = new PegConfig(
            false, Set.of(), OffsetMode.NO_OFFSET,
            UnavailableRefAction.ACCEPT_AND_HOLD,
            NonContPhaseAction.HOLD_DORMANT, 8);

    private final boolean enabled;
    private final Set<Byte> enabledTypes;
    private final OffsetMode offsetMode;
    private final UnavailableRefAction unavailableRefAction;
    private final NonContPhaseAction nonContPhaseAction;
    private final int cascadeDepthLimit;

    /// Creates a new peg configuration.
    ///
    /// @param enabledArg whether peg orders are enabled
    /// @param enabledTypesArg set of enabled peg type wire values
    /// @param offsetModeArg offset restriction policy
    /// @param unavailableRefActionArg action when reference price is unavailable
    /// @param nonContPhaseActionArg action during non-continuous trading phases
    /// @param cascadeDepthLimitArg maximum reprice cascade recursion depth
    public PegConfig(final boolean enabledArg, final Set<Byte> enabledTypesArg,
                     final OffsetMode offsetModeArg,
                     final UnavailableRefAction unavailableRefActionArg,
                     final NonContPhaseAction nonContPhaseActionArg,
                     final int cascadeDepthLimitArg) {
        this.enabled = enabledArg;
        this.enabledTypes = Set.copyOf(enabledTypesArg);
        this.offsetMode = offsetModeArg;
        this.unavailableRefAction = unavailableRefActionArg;
        this.nonContPhaseAction = nonContPhaseActionArg;
        this.cascadeDepthLimit = cascadeDepthLimitArg;
    }

    /// Returns whether peg orders are globally enabled.
    ///
    /// @return true if peg orders are enabled
    public boolean enabled() {
        return enabled;
    }

    /// Returns the set of enabled peg type wire values.
    ///
    /// @return immutable set of enabled peg type wire values
    public Set<Byte> enabledTypes() {
        return enabledTypes;
    }

    /// Returns the offset restriction mode.
    ///
    /// @return the offset mode
    public OffsetMode offsetMode() {
        return offsetMode;
    }

    /// Returns the action when the reference price is unavailable.
    ///
    /// @return the unavailable reference action
    public UnavailableRefAction unavailableRefAction() {
        return unavailableRefAction;
    }

    /// Returns the action during non-continuous trading phases.
    ///
    /// @return the non-continuous phase action
    public NonContPhaseAction nonContPhaseAction() {
        return nonContPhaseAction;
    }

    /// Returns the maximum cascade depth for reprice passes.
    ///
    /// @return the cascade depth limit
    public int cascadeDepthLimit() {
        return cascadeDepthLimit;
    }
}
