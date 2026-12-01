/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix44standard;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;

import org.agrona.concurrent.UnsafeBuffer;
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
import com.soliscode.market.session.fixoe.FixDataFields;
import com.soliscode.market.session.fixoe.plugins.FieldWalk;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeDecoders.CancelDecoder;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeDecoders.MassCancel;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeDecoders.OrderDecoder;

import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.otf.OtfParser;

/// The in-tree FIX 4.4 order-entry dialect, `fix.4.4.oe.standard` (F-040 / ADR-036, Rule
/// MIG-1): the venue's pre-plugin FIX 4.4 order entry re-expressed behind the SPI, with no
/// change on the wire (Rule MIG-2).
///
/// - **Inbound**: `NewOrderSingle (35=D)`, `OrderCancelRequest (35=F)`,
///   `OrderCancelReplaceRequest (35=G)` and `OrderMassCancelRequest (35=q)` are tag-walked
///   into reusable views ([Fix44OeDecoders]).
/// - **Outbound**: `ExecutionReport (35=8)`, `OrderCancelReject (35=9)` and
///   `BusinessMessageReject (35=j)` bodies are written as raw bytes ([Fix44OeEncoders]).
///
/// Discovered through `ServiceLoader` like any other dialect (Rules OEP-1, OEP-2); it has no
/// privileged path.
///
/// Thread safety: [#decodeApplicationMessage] is for one thread (the Artio library poll
/// thread) and reuses its views; the `encode*Body` methods are stateless and thread-safe.
public final class Fix44OeStandardPlugin implements OeFixFormatPlugin {

    /// The dialect's format id.
    public static final String FORMAT_ID = "fix.4.4.oe.standard";
    /// The dialect's schema version.
    public static final int SCHEMA_VERSION = 1;

    private static final String BEGIN_STRING = "FIX.4.4";
    private static final String DICTIONARY_RESOURCE = "artio/FIX44.xml";
    private static final int MAX_BODY_BYTES = 8 * 1024;

    private static final long MSG_TYPE_NEW_ORDER_SINGLE = 'D';
    private static final long MSG_TYPE_ORDER_CANCEL_REQUEST = 'F';
    private static final long MSG_TYPE_ORDER_CANCEL_REPLACE = 'G';
    private static final long MSG_TYPE_ORDER_MASS_CANCEL = 'q';

    private static final OePluginManifest MANIFEST = new OePluginManifest(
            FORMAT_ID, SCHEMA_VERSION, BEGIN_STRING, Optional.empty(), Optional.empty(), MAX_BODY_BYTES);
    private static final OeCapabilities CAPABILITIES = new OeCapabilities(
            Set.of("D", "F", "G", "q"), Set.of("8", "9", "j", "r"), false);

    private final OrderDecoder orderDecoder = new OrderDecoder();
    private final CancelDecoder cancelDecoder = new CancelDecoder();
    private final MassCancel massCancelDecoder = new MassCancel();
    private final FieldWalk massCancelWalk = new FieldWalk(FixDataFields::fix44DataTag);
    private final OtfParser orderParser = new OtfParser(orderDecoder, new LongDictionary());
    private final OtfParser cancelParser = new OtfParser(cancelDecoder, new LongDictionary());
    private final UnsafeBuffer inbound = new UnsafeBuffer(new byte[0]);

    /// Creates the plugin (`ServiceLoader` requires the public no-arg constructor).
    public Fix44OeStandardPlugin() {
    }

    @Override
    public OePluginManifest manifest() {
        return MANIFEST;
    }

    /// Returns [PluginApiVersion#CURRENT]: the in-tree plugin is built with the venue (ADR 051).
    ///
    /// @return the plugin API version this plugin was built against
    @Override
    public String pluginApiVersion() {
        return PluginApiVersion.CURRENT;
    }

    @Override
    public InputStream dictionarySource() {
        InputStream stream = Fix44OeStandardPlugin.class.getClassLoader().getResourceAsStream(DICTIONARY_RESOURCE);
        if (stream != null) {
            return stream;
        }
        return new ByteArrayInputStream(
                "<fix major=\"4\" minor=\"4\"><header/><trailer/><messages/><fields/></fix>"
                        .getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public OeCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public void start(final OeStartupContext ctx) {
        // Stateless beyond the reusable decoders built with the instance.
    }

    @Override
    public void stop() {
        // Nothing to release.
    }

    @Override
    public boolean decodeApplicationMessage(final long msgType, final byte[] buf, final int offset,
                                            final int length, final OeRequestSink sink) {
        if (msgType == MSG_TYPE_NEW_ORDER_SINGLE) {
            decodeOrder(buf, offset, length);
            sink.onNewOrder(orderDecoder);
        } else if (msgType == MSG_TYPE_ORDER_CANCEL_REPLACE) {
            decodeOrder(buf, offset, length);
            sink.onCancelReplace(orderDecoder);
        } else if (msgType == MSG_TYPE_ORDER_CANCEL_REQUEST) {
            cancelDecoder.reset();
            inbound.wrap(buf);
            cancelParser.onMessage(inbound, offset, length);
            sink.onCancel(cancelDecoder);
        } else if (msgType == MSG_TYPE_ORDER_MASS_CANCEL) {
            massCancelDecoder.start();
            massCancelWalk.read(msgType, buf, offset, length, massCancelDecoder);
            sink.onMassCancel(massCancelDecoder);
        } else {
            return false;
        }
        return true;
    }

    private void decodeOrder(final byte[] buf, final int offset, final int length) {
        orderDecoder.reset();
        inbound.wrap(buf);
        orderParser.onMessage(inbound, offset, length);
    }

    @Override
    public int encodeExecutionReportBody(final OeExecReportView view, final byte[] out, final int offset) {
        return Fix44OeEncoders.executionReport(view, out, offset);
    }

    @Override
    public int encodeOrderCancelRejectBody(final OeCancelRejectView view, final byte[] out, final int offset) {
        return Fix44OeEncoders.orderCancelReject(view, out, offset);
    }

    @Override
    public int encodeBusinessRejectBody(final OeRejectView view, final byte[] out, final int offset) {
        return Fix44OeEncoders.businessReject(view, out, offset);
    }

    @Override
    public int encodeMassCancelReportBody(final OeMassCancelReportView view, final byte[] out, final int offset) {
        return Fix44OeEncoders.massCancelReport(view, out, offset);
    }

    @Override
    public @Nullable OeThrottleExtension throttleExtension() {
        return null;
    }
}
