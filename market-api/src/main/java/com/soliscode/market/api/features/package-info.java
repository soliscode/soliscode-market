/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Venue feature catalog (Feature 034).
///
/// Declarative enumeration of which FIX-protocol features the platform exposes:
/// order types, time-in-force values, sides, peg types, exec-inst flags, mass
/// operations, quote management, cross/multi-leg, post-trade, market data,
/// pre-trade behaviours, session-layer features, and auxiliary channels.
///
/// 13 category enums implement [com.soliscode.market.api.features.CatalogValue];
/// each constant carries a [com.soliscode.market.api.features.FeatureStatus]
/// of either `Implemented` or `Unimplemented(taskId)`. The
/// [com.soliscode.market.api.features.MarketFeatureSet] record holds 13
/// `EnumSet<*>` fields and exposes one allocation-free `supports(...)` overload
/// per category.
///
/// All types in this package are annotation-free (no Spring, no Jackson,
/// no Lombok). Spring binding lives in `market-app`'s
/// `MarketProperties.FeaturesConfig` and `FeatureCatalogConfiguration`.
///
/// See also:
///   - `docs/system-design/features/034-feature-catalog/`
///   - `docs/system-design/system/decisions/017-feature-catalog.md`
///   - `docs/tech-design/features/034-feature-catalog.md`
@NullMarked
package com.soliscode.market.api.features;

import org.jspecify.annotations.NullMarked;
