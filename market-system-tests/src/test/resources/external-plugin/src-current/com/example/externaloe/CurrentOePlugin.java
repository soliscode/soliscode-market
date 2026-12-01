/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.example.externaloe;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Optional;
import java.util.ServiceLoader;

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

/// T-0413: an order-entry dialect plugin built outside the venue's modules, against the published
/// `market-plugin-api` alone (compiled by `ExternalPluginSystemTest` at run time). It declares the
/// version it was compiled against, `PluginApiVersion.CURRENT`. It delegates to the venue's standard FIX 4.4 dialect, found through the plugin API, except
/// that every execution report it encodes carries `Text (58) = external plugin`.
public final class CurrentOePlugin implements OeFixFormatPlugin {

    static final String FORMAT_ID = "external.current.fix.4.4.oe";
    static final String TEXT = "external plugin 2.0";
    private static final String BASE = "fix.4.4.oe.standard";

    private final OeFixFormatPlugin base;

    /// Finds the venue's standard dialect.
    public CurrentOePlugin() {
        ClassLoader loader = CurrentOePlugin.class.getClassLoader();
        base = ServiceLoader.load(OeFixFormatPlugin.class, loader).stream()
                .filter(p -> p.type() != CurrentOePlugin.class)
                .map(ServiceLoader.Provider::get)
                .filter(p -> BASE.equals(p.manifest().formatId()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no " + BASE + " dialect"));
    }

    @Override
    public OePluginManifest manifest() {
        return new OePluginManifest(FORMAT_ID, 1, "FIX.4.4", Optional.empty(), Optional.empty(), 0);
    }

    @Override
    public String pluginApiVersion() {
        return PluginApiVersion.CURRENT;
    }

    @Override
    public InputStream dictionarySource() throws IOException {
        return base.dictionarySource();
    }

    @Override
    public OeCapabilities capabilities() {
        return base.capabilities();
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
    public boolean decodeApplicationMessage(final long msgType, final byte[] buf, final int offset, final int length,
            final OeRequestSink sink) {
        return base.decodeApplicationMessage(msgType, buf, offset, length, sink);
    }

    @Override
    public int encodeExecutionReportBody(final OeExecReportView view, final byte[] out, final int offset) {
        return base.encodeExecutionReportBody(withText(view), out, offset);
    }

    /// The report with `Text` replaced: a proxy over this call's own view, forwarding every other
    /// method (those added in later plugin API versions too). Several threads encode reports at once
    /// (`OeFixFormatPlugin`, "Threading"), so nothing is shared between calls. A test-only shortcut:
    /// the reflective proxy allocates on every call, against the interface's allocation-free rule.
    private static OeExecReportView withText(final OeExecReportView view) {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "hasText":
                    return Boolean.TRUE;
                case "text":
                    return TEXT;
                default:
                    try {
                        return method.invoke(view, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
            }
        };
        return (OeExecReportView) Proxy.newProxyInstance(CurrentOePlugin.class.getClassLoader(),
                new Class<?>[] {OeExecReportView.class}, handler);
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
    public int encodeMassCancelReportBody(final OeMassCancelReportView view, final byte[] out, final int offset) {
        return base.encodeMassCancelReportBody(view, out, offset);
    }

    @Override
    public OeThrottleExtension throttleExtension() {
        return base.throttleExtension();
    }
}
