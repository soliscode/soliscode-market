/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import java.io.InputStream;
import java.util.Optional;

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

/// Order-entry plugins for the discovery tests (T-0413), named in service files that only the tests
/// put in a plugin directory (`TestPluginJars`). Discovery reads only their manifest and declared
/// version, so nothing else is implemented.
public final class TestOePlugins {

    private TestOePlugins() {
    }

    /// A plugin with a format id and a declared version; the rest is never called.
    abstract static class Base implements OeFixFormatPlugin {

        private final String formatId;

        Base(final String formatIdArg) {
            this.formatId = formatIdArg;
        }

        @Override
        public OePluginManifest manifest() {
            return new OePluginManifest(formatId, 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0);
        }

        @Override
        public InputStream dictionarySource() {
            throw new UnsupportedOperationException();
        }

        @Override
        public OeCapabilities capabilities() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void start(final OeStartupContext ctx) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void stop() {
        }

        @Override
        public boolean decodeApplicationMessage(final long msgType, final byte[] buf, final int offset,
                final int length, final OeRequestSink sink) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int encodeExecutionReportBody(final OeExecReportView view, final byte[] out, final int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int encodeOrderCancelRejectBody(final OeCancelRejectView view, final byte[] out, final int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int encodeBusinessRejectBody(final OeRejectView view, final byte[] out, final int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int encodeMassCancelReportBody(final OeMassCancelReportView view, final byte[] out,
                final int offset) {
            throw new UnsupportedOperationException();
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

    /// Declares the venue's own version.
    public static final class Current extends Base {
        /// Creates the plugin.
        public Current() {
            super("test.current");
        }

        @Override
        public String pluginApiVersion() {
            return PluginApiVersion.CURRENT;
        }
    }

    /// Has no `pluginApiVersion()`, as a 1.x plugin that declared none: the call is an
    /// [AbstractMethodError].
    public static final class Undeclared extends Base {
        /// Creates the plugin.
        public Undeclared() {
            super("test.undeclared");
        }

        @Override
        public String pluginApiVersion() {
            throw new AbstractMethodError("pluginApiVersion()");
        }
    }

    /// Declares 8.0.0, the API's version before it was numbered 0.1.n (T-0585).
    public static final class Older extends Base {
        /// Creates the plugin.
        public Older() {
            super("test.older");
        }

        @Override
        public String pluginApiVersion() {
            return "8.0.0";
        }
    }

    /// Declares a version newer than the venue's.
    public static final class Newer extends Base {
        /// Creates the plugin.
        public Newer() {
            super("test.newer");
        }

        @Override
        public String pluginApiVersion() {
            return "0.1.99";
        }
    }

    /// Declares something that is not a version.
    public static final class Malformed extends Base {
        /// Creates the plugin.
        public Malformed() {
            super("test.malformed");
        }

        @Override
        public String pluginApiVersion() {
            return "not a version";
        }
    }

    /// Its manifest fails to link, as a plugin built against a newer API whose manifest uses a type
    /// the venue lacks would.
    public static final class ManifestUnlinked extends Base {
        /// Creates the plugin.
        public ManifestUnlinked() {
            super("test.manifest.unlinked");
        }

        @Override
        public OePluginManifest manifest() {
            throw new NoClassDefFoundError("com/soliscode/market/api/fixoe/spi/OeFutureType");
        }
    }

    /// Its declared version fails to link.
    public static final class VersionUnlinked extends Base {
        /// Creates the plugin.
        public VersionUnlinked() {
            super("test.version.unlinked");
        }

        @Override
        public String pluginApiVersion() {
            throw new NoSuchMethodError("com.soliscode.market.api.plugin.PluginApiVersion.future()");
        }
    }
}
