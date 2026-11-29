/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.plugin.fixture;

/// T-0413: a public type in another package than the signature reader, with a protected nested
/// enum, for `PluginApiSignaturesTest`: its constants are read with their ordinals.
public class ExposedElsewhere {

    /// Creates it.
    public ExposedElsewhere() {
    }

    /// Returns the first mode, so the class is a type to extend, not a holder of types.
    ///
    /// @return [Mode#FIRST]
    public Object first() {
        return Mode.FIRST;
    }

    /// An enum a subclass can use.
    protected enum Mode {
        /// The first.
        FIRST,
        /// The second.
        SECOND
    }
}
