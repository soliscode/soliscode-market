/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.plugin;

/// T-0413: a public type with a protected and a package-private member type, for
/// `PluginApiSignaturesTest`: a plugin's subclass sees the protected one, so it is in the lists.
public class ExposedForSignatures {

    /// A constant a subclass sees, copied into its class file.
    protected static final int LIMIT = 3;

    /// Creates it.
    public ExposedForSignatures() {
    }

    /// Returns the limit, so the class is a type to extend, not a holder of statics.
    ///
    /// @return [#LIMIT]
    public int limit() {
        return LIMIT;
    }

    /// Declares a checked exception, which an override and a caller are compiled against.
    ///
    /// @throws java.io.IOException never
    public void open() throws java.io.IOException {
    }

    /// A member type a subclass can use.
    protected static class ForSubclasses {

        /// Creates it.
        protected ForSubclasses() {
        }

        /// Returns a value.
        ///
        /// @return 1
        public int value() {
            return 1;
        }
    }

    /// A member type no plugin sees.
    static class Hidden {
    }
}
