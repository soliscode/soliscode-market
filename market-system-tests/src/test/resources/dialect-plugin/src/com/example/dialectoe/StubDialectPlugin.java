/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.example.dialectoe;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;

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

/// T-0181: a second FIX.4.4-family order-entry dialect for `OeDialectNegotiationSystemTest`, compiled
/// at run time against the published `market-plugin-api` alone and loaded from the plugin directory.
/// It delegates to the venue's standard FIX 4.4 dialect, and differs from it in three ways the test
/// can see:
///   - inbound, it takes a lower-case `Symbol (55)`, which it upper-cases before the standard decode
///     (the standard dialect passes it on, and the venue refuses it as an unknown instrument);
///   - outbound, every execution report it encodes carries `Text (58) = stub dialect`;
///   - it does not declare `OrderMassCancelRequest (35=q)`.
public final class StubDialectPlugin implements OeFixFormatPlugin {

    static final String FORMAT_ID = "test.stub.fix.4.4.oe";
    static final String TEXT = "stub dialect";
    private static final String BASE = "fix.4.4.oe.standard";
    private static final byte SOH = 1;

    private final OeFixFormatPlugin base;

    /// Finds the venue's standard dialect.
    public StubDialectPlugin() {
        ClassLoader loader = StubDialectPlugin.class.getClassLoader();
        base = ServiceLoader.load(OeFixFormatPlugin.class, loader).stream()
                .filter(p -> p.type() != StubDialectPlugin.class)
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
        return new OeCapabilities(Set.of("D", "F", "G"), Set.of("8", "9", "j", "r"), false);
    }

    @Override
    public void start(final OeStartupContext ctx) throws Exception {
        base.start(ctx);
    }

    @Override
    public void stop() throws Exception {
        base.stop();
    }

    /// Decodes a copy whose `Symbol` is upper-cased. A test-only shortcut: the copy allocates.
    @Override
    public boolean decodeApplicationMessage(final long msgType, final byte[] buf, final int offset, final int length,
            final OeRequestSink sink) {
        byte[] copy = Arrays.copyOfRange(buf, offset, offset + length);
        for (int i = 0; i + 3 < copy.length; i++) {
            if ((i == 0 || copy[i - 1] == SOH) && copy[i] == '5' && copy[i + 1] == '5' && copy[i + 2] == '=') {
                for (int j = i + 3; j < copy.length && copy[j] != SOH; j++) {
                    copy[j] = (byte) Character.toUpperCase((char) copy[j]);
                }
            }
        }
        return base.decodeApplicationMessage(msgType, copy, 0, length, sink);
    }

    @Override
    public int encodeExecutionReportBody(final OeExecReportView view, final byte[] out, final int offset) {
        return base.encodeExecutionReportBody(withText(view), out, offset);
    }

    /// The report with `Text` replaced, by a proxy over this call's own view (a test-only shortcut:
    /// the proxy allocates).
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
        return (OeExecReportView) Proxy.newProxyInstance(StubDialectPlugin.class.getClassLoader(),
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
