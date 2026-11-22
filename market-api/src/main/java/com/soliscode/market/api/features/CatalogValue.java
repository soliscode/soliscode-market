/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Marker interface implemented by every category enum in this package.
/// Lets generic gate code write `featureSet.supports(catalogValue)` and
/// `featureRejectText(catalogValue)` without knowing the concrete enum
/// type at the call site.
///
/// Each implementation is an `enum` whose constants pair a name with a
/// [FeatureStatus] and a [FeatureCategory]. The `name()` method comes
/// from `Enum`; the other two are declared here for uniform access.
public interface CatalogValue {

    /// Wiring status of this catalog value.
    ///
    /// @return [FeatureStatus.Implemented] when the runtime gates and
    ///         consumers handle this value, otherwise [FeatureStatus.Unimplemented]
    ///         carrying the BOARD task that will implement it
    FeatureStatus status();

    /// The enclosing [FeatureCategory].
    ///
    /// @return one of the 13 catalog categories
    FeatureCategory category();

    /// Enum constant name (e.g. `"LIMIT"`, `"MASS_CANCEL"`). Comes from
    /// `Enum#name()` — listed here so the marker exposes everything a
    /// generic gate needs without an `Enum<?>` cast.
    ///
    /// @return the enum constant name
    String name();
}
