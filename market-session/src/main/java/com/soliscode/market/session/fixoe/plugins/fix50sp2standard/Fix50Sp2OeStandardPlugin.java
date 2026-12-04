/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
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
import com.soliscode.market.api.fixoe.spi.OeUserNotificationView;
import com.soliscode.market.api.fixoe.spi.OeUserRequestSink;
import com.soliscode.market.api.fixoe.spi.OeUserResponseView;
import com.soliscode.market.api.plugin.PluginApiVersion;
import com.soliscode.market.session.fixoe.FixDataFields;
import com.soliscode.market.session.fixoe.plugins.FieldWalk;

/// The standard FIX 5.0 SP2 order-entry dialect, `fix.5.0sp2.oe.standard` (Feature 040 §6.2, T-0182):
/// FIXT.1.1 sessions with ApplVerID 9. It also has the FIX throttle extension (Rule CAP-3): it
/// decodes and encodes the messages, which the session layer uses (T-0376).
///
/// Threading: as [OeFixFormatPlugin] says. The decoders are reused on the library's poll thread, and
/// the encoders keep no state.
public final class Fix50Sp2OeStandardPlugin implements OeFixFormatPlugin {

    /// The dialect's format id.
    public static final String FORMAT_ID = "fix.5.0sp2.oe.standard";
    /// The dialect's schema version.
    public static final int SCHEMA_VERSION = 1;

    private static final String BEGIN_STRING = "FIXT.1.1";
    private static final String APPL_VER_ID = "9";
    private static final int MAX_BODY_BYTES = 8 * 1024;
    private static final long NEW_ORDER_SINGLE = 'D';
    private static final long ORDER_CANCEL_REQUEST = 'F';
    private static final long ORDER_CANCEL_REPLACE_REQUEST = 'G';
    private static final long ORDER_MASS_CANCEL_REQUEST = 'q';

    private static final OePluginManifest MANIFEST = new OePluginManifest(FORMAT_ID, SCHEMA_VERSION, BEGIN_STRING,
            Optional.empty(), Optional.of(APPL_VER_ID), MAX_BODY_BYTES);
    private static final OeCapabilities CAPABILITIES = new OeCapabilities(
            Set.of("D", "F", "G", "q", "BE"), Set.of("8", "9", "j", "r", "BF", "CB"), true);

    private final FieldWalk walk = new FieldWalk(FixDataFields::dataTag);
    private final Fix50Sp2OrderDecoder order = new Fix50Sp2OrderDecoder();
    private final Fix50Sp2OtherDecoders.Cancel cancel = new Fix50Sp2OtherDecoders.Cancel();
    private final Fix50Sp2OtherDecoders.MassCancel massCancel = new Fix50Sp2OtherDecoders.MassCancel();
    private final OeThrottleExtension throttleExtension = new Extension();

    /// Creates the plugin.
    public Fix50Sp2OeStandardPlugin() {
    }

    @Override
    public OePluginManifest manifest() {
        return MANIFEST;
    }

    @Override
    public String pluginApiVersion() {
        return PluginApiVersion.CURRENT;
    }

    /// The dialect's decoders and encoders use no dictionary, and Artio's own FIXT.1.1 one is used for
    /// the session.
    @Override
    public InputStream dictionarySource() {
        return new ByteArrayInputStream(("<fix type=\"FIXT\" major=\"1\" minor=\"1\">"
                + "<header/><trailer/><messages/><components/><fields/></fix>").getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public OeCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public void start(final OeStartupContext ctx) {
        // Nothing beyond the decoders built with the instance.
    }

    @Override
    public void stop() {
        // Nothing to release.
    }

    @Override
    public boolean decodeApplicationMessage(final long msgType, final byte[] buf, final int offset,
            final int length, final OeRequestSink sink) {
        if (msgType == NEW_ORDER_SINGLE) {
            order.start(Fix50Sp2Fields.NEW_ORDER);
            walk.read(msgType, buf, offset, length, order);
            sink.onNewOrder(order);
        } else if (msgType == ORDER_CANCEL_REPLACE_REQUEST) {
            order.start(Fix50Sp2Fields.REPLACE);
            walk.read(msgType, buf, offset, length, order);
            sink.onCancelReplace(order);
        } else if (msgType == ORDER_CANCEL_REQUEST) {
            cancel.start();
            walk.read(msgType, buf, offset, length, cancel);
            sink.onCancel(cancel);
        } else if (msgType == ORDER_MASS_CANCEL_REQUEST) {
            massCancel.start();
            walk.read(msgType, buf, offset, length, massCancel);
            sink.onMassCancel(massCancel);
        } else {
            return false; // BE has its own decoder, in the throttle extension
        }
        return true;
    }

    @Override
    public int encodeExecutionReportBody(final OeExecReportView view, final byte[] out, final int offset) {
        return Fix50Sp2OeEncoders.executionReport(view, out, offset);
    }

    @Override
    public int encodeOrderCancelRejectBody(final OeCancelRejectView view, final byte[] out, final int offset) {
        return Fix50Sp2OeEncoders.orderCancelReject(view, out, offset);
    }

    @Override
    public int encodeBusinessRejectBody(final OeRejectView view, final byte[] out, final int offset) {
        return Fix50Sp2OeEncoders.businessReject(view, out, offset);
    }

    @Override
    public int encodeMassCancelReportBody(final OeMassCancelReportView view, final byte[] out, final int offset) {
        return Fix50Sp2OeEncoders.massCancelReport(view, out, offset);
    }

    @Override
    public OeThrottleExtension throttleExtension() {
        return throttleExtension;
    }

    /// The throttle extension's messages.
    private static final class Extension implements OeThrottleExtension {

        private final FieldWalk walk = new FieldWalk(FixDataFields::dataTag);
        private final Fix50Sp2OtherDecoders.UserRequest userRequest = new Fix50Sp2OtherDecoders.UserRequest();

        @Override
        public void decodeUserRequest(final byte[] buf, final int offset, final int length,
                final OeUserRequestSink sink) {
            userRequest.start();
            walk.read('B' | 'E' << 8, buf, offset, length, userRequest);
            sink.onUserRequest(userRequest);
        }

        @Override
        public int encodeUserNotificationBody(final OeUserNotificationView view, final byte[] out,
                final int offset) {
            return Fix50Sp2OeEncoders.userNotification(view, out, offset);
        }

        @Override
        public int encodeUserResponseBody(final OeUserResponseView view, final byte[] out, final int offset) {
            return Fix50Sp2OeEncoders.userResponse(view, out, offset);
        }
    }
}
