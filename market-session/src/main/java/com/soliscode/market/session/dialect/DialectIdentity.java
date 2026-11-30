/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.dialect;

import java.util.Objects;
import java.util.Optional;

import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.api.fixoe.spi.OePluginManifest;

/// T-0181: what [SessionDialectResolver] checks a Logon against: a dialect's format id, its
/// `BeginString (8)` and, for FIXT.1.1, its `ApplVerID`. The market-data and the order-entry plugins
/// each have a manifest type of their own; both reduce to this.
///
/// @param formatId the plugin's format id
/// @param beginString the session's `BeginString`
/// @param applVerId the application version, present for a FIXT.1.1 dialect
public record DialectIdentity(String formatId, String beginString, Optional<String> applVerId) {

    /// Validates that every part is present.
    public DialectIdentity {
        Objects.requireNonNull(formatId, "formatId");
        Objects.requireNonNull(beginString, "beginString");
        Objects.requireNonNull(applVerId, "applVerId");
    }

    /// Returns a market-data plugin's identity.
    ///
    /// @param manifest the plugin's manifest
    /// @return its identity
    public static DialectIdentity of(final PluginManifest manifest) {
        return new DialectIdentity(manifest.formatId(), manifest.beginString(), manifest.applVerId());
    }

    /// Returns an order-entry plugin's identity.
    ///
    /// @param manifest the plugin's manifest
    /// @return its identity
    public static DialectIdentity of(final OePluginManifest manifest) {
        return new DialectIdentity(manifest.formatId(), manifest.beginString(), manifest.applVerId());
    }
}
