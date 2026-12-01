/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
import com.soliscode.market.api.fixoe.spi.OeUserNotificationView;
import com.soliscode.market.api.fixoe.spi.OeUserRequestSink;
import com.soliscode.market.api.fixoe.spi.OeUserResponseView;

/// Fault-isolation wrapper around an [OeFixFormatPlugin] (F-040 / ADR-036). A
/// buggy dialect plugin must not crash the Artio library poll thread or the
/// matching-event path: the per-message `decode*` / `encode*` calls are wrapped so
/// a thrown `Throwable` is caught, counted, and throttle-logged, and a safe
/// default is returned (`false` for decode, `-1` for encode — the platform then
/// emits no message / a reject). Lifecycle methods (`manifest`,
/// `dictionarySource`, `capabilities`) and `start` are delegated directly —
/// `start` failures must fail boot (Rule DEP-3) — while `stop` is best-effort.
public final class SafeOePluginProxy implements OeFixFormatPlugin {

    private final OeFixFormatPlugin delegate;
    private final OePluginManifest manifest;
    private final @Nullable OeThrottleExtension throttleExtension;
    private final Logger log;
    private final AtomicLong errorCount = new AtomicLong();

    /// Wraps the given plugin.
    ///
    /// @param delegateArg the plugin to isolate
    public SafeOePluginProxy(final OeFixFormatPlugin delegateArg) {
        this.delegate = delegateArg;
        this.manifest = delegateArg.manifest();
        OeThrottleExtension extension = delegateArg.throttleExtension();
        this.throttleExtension = extension != null ? new SafeThrottleExtension(extension) : null;
        this.log = LoggerFactory.getLogger("oe-fix-plugin." + manifest.formatId());
    }

    @Override
    public OePluginManifest manifest() {
        return manifest;
    }

    @Override
    public String pluginApiVersion() {
        return delegate.pluginApiVersion();
    }

    @Override
    public InputStream dictionarySource() throws IOException {
        return delegate.dictionarySource();
    }

    @Override
    public OeCapabilities capabilities() {
        return delegate.capabilities();
    }

    @Override
    public void start(final OeStartupContext ctx) throws Exception {
        delegate.start(ctx);
    }

    @Override
    public void stop() {
        try {
            delegate.stop();
        } catch (final Exception e) {
            log.warn("oe-fix plugin {} threw on stop()", manifest.formatId(), e);
        }
    }

    @Override
    public boolean decodeApplicationMessage(final long msgType, final byte[] buf,
                                            final int offset, final int length,
                                            final OeRequestSink sink) {
        try {
            return delegate.decodeApplicationMessage(msgType, buf, offset, length, sink);
        } catch (final Throwable t) {
            onFailure(t, "decodeApplicationMessage");
            return false;
        }
    }

    @Override
    public int encodeExecutionReportBody(final OeExecReportView view, final byte[] out, final int offset) {
        try {
            return delegate.encodeExecutionReportBody(view, out, offset);
        } catch (final Throwable t) {
            onFailure(t, "encodeExecutionReportBody");
            return -1;
        }
    }

    @Override
    public int encodeOrderCancelRejectBody(final OeCancelRejectView view, final byte[] out, final int offset) {
        try {
            return delegate.encodeOrderCancelRejectBody(view, out, offset);
        } catch (final Throwable t) {
            onFailure(t, "encodeOrderCancelRejectBody");
            return -1;
        }
    }

    @Override
    public int encodeBusinessRejectBody(final OeRejectView view, final byte[] out, final int offset) {
        try {
            return delegate.encodeBusinessRejectBody(view, out, offset);
        } catch (final Throwable t) {
            onFailure(t, "encodeBusinessRejectBody");
            return -1;
        }
    }

    /// Total isolated failures across this plugin's `decode*` / `encode*` calls.
    ///
    /// @return the cumulative failure count
    public long errorCount() {
        return errorCount.get();
    }

    private void onFailure(final Throwable t, final String op) {
        final long n = errorCount.incrementAndGet();
        // Throttle: first few then every 100th, so a hot fault does not flood logs.
        if (n <= 5L || (n % 100L) == 0L) {
            log.error("oe-fix plugin {} failed in {} (errorCount={})", manifest.formatId(), op, n, t);
        }
    }

    @Override
    public int encodeMassCancelReportBody(final OeMassCancelReportView view, final byte[] out, final int offset) {
        try {
            return delegate.encodeMassCancelReportBody(view, out, offset);
        } catch (final Throwable t) {
            onFailure(t, "encodeMassCancelReportBody");
            return -1;
        }
    }

    @Override
    public @Nullable OeThrottleExtension throttleExtension() {
        return throttleExtension;
    }

    /// The plugin's throttle extension, isolated as the plugin is.
    private final class SafeThrottleExtension implements OeThrottleExtension {

        private final OeThrottleExtension extension;

        SafeThrottleExtension(final OeThrottleExtension extensionArg) {
            this.extension = extensionArg;
        }

        @Override
        public void decodeUserRequest(final byte[] buf, final int offset, final int length,
                final OeUserRequestSink sink) {
            try {
                extension.decodeUserRequest(buf, offset, length, sink);
            } catch (final Throwable t) {
                onFailure(t, "decodeUserRequest");
            }
        }

        @Override
        public int encodeUserNotificationBody(final OeUserNotificationView view, final byte[] out,
                final int offset) {
            try {
                return extension.encodeUserNotificationBody(view, out, offset);
            } catch (final Throwable t) {
                onFailure(t, "encodeUserNotificationBody");
                return -1;
            }
        }

        @Override
        public int encodeUserResponseBody(final OeUserResponseView view, final byte[] out, final int offset) {
            try {
                return extension.encodeUserResponseBody(view, out, offset);
            } catch (final Throwable t) {
                onFailure(t, "encodeUserResponseBody");
                return -1;
            }
        }
    }
}
