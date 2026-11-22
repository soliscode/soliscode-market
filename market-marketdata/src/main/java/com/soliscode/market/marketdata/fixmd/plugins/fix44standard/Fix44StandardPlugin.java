/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import com.soliscode.market.api.fixmd.spi.PluginManifest;

/// In-tree reference plugin for the standard FIX 4.4 market-data dialect.
///
/// Strangler-fig extraction of F-026's `SnapshotEncoder` / `DepthWriter` /
/// `DeltaEncoder`. The body encoding (the `35=W`/`35=X`/`35=f`/`35=h` tag set,
/// `MDEntryPx (270)` as a FIX 4.4 decimal price, the `MDReqID` splice tracking,
/// the `35=Y` reject) lives in [AbstractStandardMdFormatPlugin] — it is
/// version-stable and shared with the FIX 5.0 SP2 plugin (ADR-034). This class
/// supplies only the FIX 4.4 identity: `formatId fix.4.4.standard`,
/// `beginString FIX.4.4`, no `ApplVerID`, and the FIX 4.4 dictionary source.
/// Wire framing is owned by Artio's `MdArtioFixFramer`.
public final class Fix44StandardPlugin extends AbstractStandardMdFormatPlugin {

    /// Canonical `formatId` for this plugin.
    public static final String FORMAT_ID = "fix.4.4.standard";

    /// SPI schema version implemented by this plugin.
    public static final int SCHEMA_VERSION = 1;

    private static final String BEGIN_STRING = "FIX.4.4";

    private static final String MINIMAL_DICT_XML =
            "<fix major=\"4\" minor=\"4\">"
                    + "<header></header>"
                    + "<messages></messages>"
                    + "<trailer></trailer>"
                    + "<components></components>"
                    + "<fields></fields>"
                    + "</fix>";

    /// Creates the plugin. Invoked by the SPI `ServiceLoader`; the plugin
    /// holds no construction-time state beyond its zero-initialized fields.
    public Fix44StandardPlugin() {
    }

    @Override
    public PluginManifest manifest() {
        return new PluginManifest(
                FORMAT_ID, SCHEMA_VERSION, BEGIN_STRING,
                Optional.empty(), Optional.empty(), DEFAULT_MAX_BODY_BYTES);
    }

    @Override
    public InputStream dictionarySource() {
        final InputStream stream = getClass().getClassLoader().getResourceAsStream("FIX44.xml");
        if (stream != null) {
            return stream;
        }
        return new ByteArrayInputStream(MINIMAL_DICT_XML.getBytes(StandardCharsets.UTF_8));
    }
}
