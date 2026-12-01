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

    /// Declares API 1.1.0, the last 1.x version.
    public static final class OldMinor extends Base {
        /// Creates the plugin.
        public OldMinor() {
            super("test.old.minor");
        }

        @Override
        public String pluginApiVersion() {
            return "1.1.0";
        }
    }

    /// Declares API 1.0.0.
    public static final class OldBaseline extends Base {
        /// Creates the plugin.
        public OldBaseline() {
            super("test.old.baseline");
        }

        @Override
        public String pluginApiVersion() {
            return "1.0.0";
        }
    }

    /// Declares the next major version.
    public static final class NextMajor extends Base {
        /// Creates the plugin.
        public NextMajor() {
            super("test.next.major");
        }

        @Override
        public String pluginApiVersion() {
            return "4.0.0";
        }
    }

    /// Declares a minor version newer than the venue's.
    public static final class NewerMinor extends Base {
        /// Creates the plugin.
        public NewerMinor() {
            super("test.newer.minor");
        }

        @Override
        public String pluginApiVersion() {
            return "3.99.0";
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
