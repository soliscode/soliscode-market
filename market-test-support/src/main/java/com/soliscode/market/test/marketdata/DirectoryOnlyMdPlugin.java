/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.marketdata;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.AbstractStandardMdFormatPlugin;

/// T-0413: a FIX market-data format plugin no service file on the class path declares, so the venue
/// finds it only when a jar in its plugin directory (`market.plugins.directory`) names it.
/// `TopologyBRelaySystemTest` puts such a jar in the relay's directory and checks the relay's
/// registry holds [#FORMAT_ID]. It encodes as the standard FIX 4.4 format; no session is bound to it.
public final class DirectoryOnlyMdPlugin extends AbstractStandardMdFormatPlugin {

    /// The plugin's format id.
    public static final String FORMAT_ID = "test.directory-only.fix.4.4";

    private static final String DICTIONARY = "<fix major=\"4\" minor=\"4\"><header></header><messages></messages>"
            + "<trailer></trailer><components></components><fields></fields></fix>";

    /// Creates the plugin.
    public DirectoryOnlyMdPlugin() {
    }

    @Override
    public PluginManifest manifest() {
        return new PluginManifest(FORMAT_ID, 1, "FIX.4.4", Optional.empty(), Optional.empty(),
                DEFAULT_MAX_BODY_BYTES);
    }

    @Override
    public InputStream dictionarySource() {
        return new ByteArrayInputStream(DICTIONARY.getBytes(StandardCharsets.UTF_8));
    }
}
