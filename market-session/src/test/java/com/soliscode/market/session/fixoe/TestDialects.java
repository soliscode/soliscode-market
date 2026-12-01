/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeCapabilities;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.api.fixoe.spi.OePluginManifest;
import com.soliscode.market.api.fixoe.spi.OeRejectView;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.api.fixoe.spi.OeStartupContext;
import com.soliscode.market.api.fixoe.spi.OeThrottleExtension;
import com.soliscode.market.api.plugin.PluginApiVersion;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

/// T-0181: dialect plugins for the tests: the standard FIX 4.4 dialect under another manifest.
public final class TestDialects {

    /// The standard dialect's format id.
    public static final String STANDARD = "fix.4.4.oe.standard";
    /// A second FIX.4.4 dialect, with no mass cancel.
    public static final String OTHER_44 = "test.fix.4.4.oe";
    /// A FIXT.1.1 dialect, application version 9.
    public static final String FIXT = "test.fix.5.0sp2.oe";
    /// A FIXT.1.1 dialect, application version 8.
    public static final String FIXT_SP1 = "test.fix.5.0sp1.oe";
    /// A FIX.4.2 dialect.
    public static final String FIX42 = "test.fix.4.2.oe";

    private TestDialects() {
    }

    /// Returns the standard FIX 4.4 dialect.
    ///
    /// @return the plugin
    public static OeFixFormatPlugin standard() {
        return new Fix44OeStandardPlugin();
    }

    /// Returns a second FIX.4.4 dialect that does not decode `35=q`.
    ///
    /// @return the plugin
    public static OeFixFormatPlugin other44() {
        return new Renamed(new OePluginManifest(OTHER_44, 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0),
                new OeCapabilities(Set.of("D", "F", "G"), Set.of("8", "9", "j", "r"), false));
    }

    /// Returns a FIXT.1.1 dialect with application version 9.
    ///
    /// @return the plugin
    public static OeFixFormatPlugin fixt() {
        return new Renamed(new OePluginManifest(FIXT, 1, "FIXT.1.1", Optional.empty(), Optional.of("9"), 0),
                new Fix44OeStandardPlugin().capabilities());
    }

    /// Returns a FIXT.1.1 dialect with application version 8, which order entry does not support.
    ///
    /// @return the plugin
    public static OeFixFormatPlugin fixtSp1() {
        return new Renamed(new OePluginManifest(FIXT_SP1, 1, "FIXT.1.1", Optional.empty(), Optional.of("8"), 0),
                new Fix44OeStandardPlugin().capabilities());
    }

    /// Returns a FIX.4.2 dialect.
    ///
    /// @return the plugin
    public static OeFixFormatPlugin fix42() {
        return new Renamed(new OePluginManifest(FIX42, 1, "FIX.4.2", Optional.empty(), Optional.empty(), 0),
                new Fix44OeStandardPlugin().capabilities());
    }

    /// The standard dialect under another manifest and capabilities.
    private static final class Renamed implements OeFixFormatPlugin {
        private final OeFixFormatPlugin base = new Fix44OeStandardPlugin();
        private final OePluginManifest manifest;
        private final OeCapabilities capabilities;

        Renamed(final OePluginManifest manifestArg, final OeCapabilities capabilitiesArg) {
            this.manifest = manifestArg;
            this.capabilities = capabilitiesArg;
        }

        @Override
        public OePluginManifest manifest() {
            return manifest;
        }

        @Override
        public InputStream dictionarySource() throws IOException {
            return base.dictionarySource();
        }

        @Override
        public OeCapabilities capabilities() {
            return capabilities;
        }

        @Override
        public void start(final OeStartupContext ctx) throws Exception {
            base.start(ctx);
        }

        @Override
        public void stop() throws Exception {
            base.stop();
        }

        @Override
        public boolean decodeApplicationMessage(final long msgType, final byte[] buf, final int offset,
                final int length, final OeRequestSink sink) {
            return base.decodeApplicationMessage(msgType, buf, offset, length, sink);
        }

        @Override
        public int encodeExecutionReportBody(final OeExecReportView view, final byte[] out, final int offset) {
            return base.encodeExecutionReportBody(view, out, offset);
        }

        @Override
        public int encodeOrderCancelRejectBody(final OeCancelRejectView view, final byte[] out, final int offset) {
            return base.encodeOrderCancelRejectBody(view, out, offset);
        }

        @Override
        public int encodeBusinessRejectBody(final OeRejectView view, final byte[] out, final int offset) {
            return base.encodeBusinessRejectBody(view, out, offset);
        }

        @Override
        public int encodeMassCancelReportBody(final OeMassCancelReportView view, final byte[] out,
                final int offset) {
            return base.encodeMassCancelReportBody(view, out, offset);
        }

        @Override
        public @Nullable OeThrottleExtension throttleExtension() {
            return null;
        }

        @Override
        public String pluginApiVersion() {
            return PluginApiVersion.CURRENT;
        }
    }
}
