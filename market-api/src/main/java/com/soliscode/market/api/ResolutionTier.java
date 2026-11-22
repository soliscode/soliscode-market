/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Origin tier for a resolved field on `InstrumentEffectiveConfig`.
///
/// Carried in `InstrumentEffectiveConfig.sourceTier` so consumers and
/// admin tooling can introspect *why* a particular field has its current
/// value. Not used on the matching critical path.
public enum ResolutionTier {

    /// Value came from the per-instrument override (tier 1).
    INSTRUMENT,

    /// Value came from the assigned group's override (tier 2).
    GROUP,

    /// Value came from the venue default (tier 3).
    VENUE
}
