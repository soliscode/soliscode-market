/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import java.util.Objects;
import java.util.Optional;

/// Immutable identity and capability declaration for an order-entry FIX dialect
/// plugin (F-040 / ADR-036). The order-entry analogue of the market-data
/// `PluginManifest`.
///
/// Accessed exactly once per plugin at boot via [OeFixFormatPlugin#manifest()].
/// Cross-plugin validation (uniqueness of `(formatId, schemaVersion)`, the
/// `applVerId`-iff-`FIXT.1.1` rule, overlay constraints) lives in the platform's
/// registry, not in this record's constructor — the registry has the cross-plugin
/// context required.
///
/// @param formatId       unique plugin identifier (e.g. `fix.4.4.oe.standard`,
///                       `fix.5.0sp2.oe.standard`, `fix.4.2.oe.standard`); the
///                       routing key for session-to-plugin binding
/// @param schemaVersion  plugin SPI schema version (currently `1`); rejected at
///                       boot if the platform does not support this version
/// @param beginString    FIX `BeginString (8)` value this plugin's sessions use
///                       (e.g. `FIX.4.2`, `FIX.4.4`, `FIXT.1.1`)
/// @param extendsBase    if present, the `formatId` of the base plugin this overlay
///                       extends; empty for standalone plugins
/// @param applVerId      FIX `ApplVerID (1128)` value; required iff `beginString`
///                       is `FIXT.1.1`; ignored otherwise
/// @param maxBodyBytes   maximum encoded application-message body size in bytes;
///                       `≤ 0` selects the platform default (8 KB)
public record OePluginManifest(
        String formatId,
        int schemaVersion,
        String beginString,
        Optional<String> extendsBase,
        Optional<String> applVerId,
        int maxBodyBytes
) {

    /// Compact constructor validating identity and shape.
    public OePluginManifest {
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
