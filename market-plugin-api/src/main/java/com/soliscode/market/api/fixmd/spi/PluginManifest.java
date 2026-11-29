/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi;

import java.util.Objects;
import java.util.Optional;

/// Immutable identity and capability declaration for a FIX market-data plugin.
///
/// Accessed exactly once per plugin at boot via [MdFixFormatPlugin#manifest()]. Validation
/// of uniqueness (FMP-3), overlay constraints (EXT-2 / EXT-5 / EXT-6), and the
/// ApplVerID-iff-FIXT.1.1 rule (DIA-5) lives in the platform's registry, not in this
/// record's constructor — the registry has the cross-plugin context required.
///
/// @param formatId       unique plugin identifier (e.g. `fix.4.4.standard`,
///                       `fix.5.0.sp2.cme`); used as the routing key for session-to-plugin
///                       binding
/// @param schemaVersion  plugin SPI schema version (currently `1`); rejected at boot if
///                       the platform does not support this version
/// @param beginString    FIX `BeginString (8)` value this plugin emits (e.g. `FIX.4.2`,
///                       `FIX.4.4`, `FIXT.1.1`)
/// @param extendsBase    if present, the `formatId` of the base plugin this overlay
///                       extends; empty for standalone plugins
/// @param applVerId      FIX `ApplVerID (1128)` value; required iff `beginString` is
///                       `FIXT.1.1` (DIA-5); ignored otherwise
/// @param maxBodyBytes   maximum encoded body size in bytes; `≤ 0` selects the platform
///                       default (8 KB)
public record PluginManifest(
        String formatId,
        int schemaVersion,
        String beginString,
        Optional<String> extendsBase,
        Optional<String> applVerId,
        int maxBodyBytes
) {

    /// Compact constructor validating identity and shape.
    public PluginManifest {
        Objects.requireNonNull(formatId, "formatId");
        if (formatId.isBlank()) {
            throw new IllegalArgumentException("formatId must not be blank");
        }
        if (schemaVersion <= 0) {
            throw new IllegalArgumentException("schemaVersion must be positive: " + schemaVersion);
        }
        Objects.requireNonNull(beginString, "beginString");
        if (beginString.isBlank()) {
            throw new IllegalArgumentException("beginString must not be blank");
        }
        Objects.requireNonNull(extendsBase, "extendsBase");
        Objects.requireNonNull(applVerId, "applVerId");
    }
}
