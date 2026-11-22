/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Builds the uniform `Text (58)` vocabulary for feature-catalog
/// rejection messages (Feature 034 §3 reject-response semantics).
///
/// Two cases:
///   - `Implemented` value disabled in config:
///     `"Feature {CATEGORY}.{VALUE} is not enabled at this venue"`
///   - `Unimplemented(taskId)` value enabled in config:
///     `"Feature {CATEGORY}.{VALUE} is not yet implemented (T-NNNN);
///       requests will be rejected"`
///
/// Operators reading rejection logs can grep their `market.features`
/// config for the catalog entry directly.
///
/// Lives in `market-api` so both `market-session` (business-port FIX
/// layer) and `market-admin` (admin-port FIX layer) can produce the
/// same uniform vocabulary without cross-module dependency.
public final class FeatureRejectText {

    private FeatureRejectText() {
        // utility class
    }

    /// Returns the canonical rejection text for the given catalog value.
    ///
    /// @param value catalog value that is disabled or unimplemented
    /// @return participant-facing `Text (58)` payload
    public static String forValue(final CatalogValue value) {
        return forValue(value.category(), value.name(), value.status());
    }

    /// Returns the canonical rejection text given category, value name,
    /// and status. Useful when the gate already split the lookup pieces
    /// (e.g. an unrecognised value where `CatalogValue` is unavailable).
    ///
    /// @param category catalog category
    /// @param name     enum constant name (SCREAMING_SNAKE_CASE)
    /// @param status   wiring status
    /// @return participant-facing `Text (58)` payload
    public static String forValue(final FeatureCategory category, final String name, final FeatureStatus status) {
        if (status instanceof FeatureStatus.Unimplemented unimplemented) {
            return "Feature " + category.name() + "." + name
                    + " is not yet implemented (" + unimplemented.taskId()
                    + "); requests will be rejected";
        }
        return "Feature " + category.name() + "." + name + " is not enabled at this venue";
    }
}
