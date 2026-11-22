/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.EnumMap;
import java.util.Map;

import com.soliscode.market.api.RejectCause;

/// Per-venue `RejectCodeMapper` (T-0054 Phase 3 / ADR 021) composing
/// a named `RejectCodePreset` with optional per-cause integer
/// overrides. The preset applies its baseline override on top of
/// the FIX-spec defaults; per-cause overrides apply on top of the
/// preset and have the final word.
///
/// Allocation-free at lookup time: the `int[]` table is built at
/// construction; `ordRejReason(cause)` is a single array index.
///
/// Adding a new `RejectCause` requires updating
/// `FixSpecRejectCodeMapper.defaultFor(...)` (the compile-time
/// regression guard); the preset overrides defined in
/// `RejectCodePreset.applyTo(...)` and any per-venue overrides are
/// optional and need only be added when the new cause should
/// diverge from FIX-spec.
public final class PresetRejectCodeMapper implements RejectCodeMapper {

    private final EnumMap<RejectCause, Integer> table;

    /// Builds a mapper from the given preset with no per-cause
    /// overrides.
    ///
    /// @param preset the preset bundle to apply
    public PresetRejectCodeMapper(final RejectCodePreset preset) {
        this(preset, Map.of());
    }

    /// Builds a mapper from the given preset with per-cause integer
    /// overrides applied on top.
    ///
    /// @param preset the preset bundle to apply
    /// @param overrides per-cause overrides; keys not in this map
    ///                  retain the preset's value. Empty map is
    ///                  permitted.
    public PresetRejectCodeMapper(final RejectCodePreset preset, final Map<RejectCause, Integer> overrides) {
        // Start from the FIX-spec defaults.
        FixSpecRejectCodeMapper baseline = new FixSpecRejectCodeMapper();
        EnumMap<RejectCause, Integer> built = new EnumMap<>(RejectCause.class);
        for (final RejectCause c : RejectCause.values()) {
            built.put(c, baseline.ordRejReason(c));
        }
        // Apply the preset's overrides.
        preset.applyTo(built);
        // Apply per-cause overrides last — operator overrides win.
        for (final Map.Entry<RejectCause, Integer> e : overrides.entrySet()) {
            built.put(e.getKey(), e.getValue());
        }
        this.table = built;
    }

    @Override
    public int ordRejReason(final RejectCause cause) {
        Integer v = table.get(cause);
        return v == null ? 0 : v;
    }
}
