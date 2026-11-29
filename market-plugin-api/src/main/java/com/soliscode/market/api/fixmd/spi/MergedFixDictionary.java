/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi;

import java.io.InputStream;

/// JDK-only view of the post-merge FIX dictionary handed to plugins via
/// [StartupContext#effectiveDictionary()].
///
/// Exposes only the merged XML bytes so plugins can construct an engine-specific
/// dictionary (e.g. `QuickFIX/J DataDictionary`) once during `start` without forcing
/// `market-api` to depend on any specific FIX engine. The platform retains its own
/// pre-parsed dictionary internally for QuickFIX/J session binding; that
/// representation is not exposed here.
public interface MergedFixDictionary {

    /// Returns the plugin's `formatId` — for diagnostics and log correlation.
    ///
    /// @return the format identifier
    String formatId();

    /// Returns a fresh `InputStream` over the merged dictionary XML bytes. Each call
    /// returns a new stream so callers may consume the bytes independently.
    ///
    /// @return an `InputStream` over the XML bytes; the caller is responsible for
    ///         closing it
    InputStream xmlBytes();

    /// Returns the total number of tags present in the merged dictionary.
    ///
    /// @return the post-merge tag count
    int tagCount();

    /// Returns the number of tags contributed by an overlay; `0` for standalone
    /// (non-overlay) plugins.
    ///
    /// @return the overlay-added tag count
    int overlayAddedTagCount();
}
