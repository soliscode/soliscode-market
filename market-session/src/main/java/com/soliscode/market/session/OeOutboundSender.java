/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

import org.agrona.DirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OePluginManifest;
import com.soliscode.market.api.fixoe.spi.OeRejectView;
import com.soliscode.market.session.fixoe.OeArtioFixFramer;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

/// Sends the order-entry application messages a dialect plugin encodes (F-040 / ADR-036, Rules
/// ENC-1 / ENC-2): the plugin writes the message body, [OeArtioFixFramer] adds the session
/// header and trailer, and the frame goes out through [SessionOutboundWriter], which assigns
/// the sequence number and sends under the session's send lock.
///
/// One instance serves every session bound to its plugin. Each sending thread has its own body
/// buffer and framer, so the three threads that send order-entry messages (the Artio library
/// poll thread, the outbound event poller and the mass-cancel timeout thread) never share
/// state, and a send allocates nothing.
///
/// Thread safety: thread-safe.
public final class OeOutboundSender {

    /// Returned by the `send*` methods when the plugin could not encode the message.
    public static final long ENCODE_FAILED = Long.MIN_VALUE;

    private static final Logger LOG = LoggerFactory.getLogger(OeOutboundSender.class);

    private static final long MSG_TYPE_EXECUTION_REPORT = '8';
    private static final long MSG_TYPE_ORDER_CANCEL_REJECT = '9';
    private static final long MSG_TYPE_BUSINESS_MESSAGE_REJECT = 'j';
    private static final int FRAME_OVERHEAD_BYTES = 512;

    private final OeFixFormatPlugin plugin;
    private final byte[] beginStringPrefix;
    private final byte[] applVerId;
    private final int bodyCapacity;
    private final ThreadLocal<SendState> state;

    /// Creates a sender for one dialect.
    ///
    /// @param pluginArg the dialect plugin that encodes the message bodies
    public OeOutboundSender(final OeFixFormatPlugin pluginArg) {
        this.plugin = pluginArg;
        OePluginManifest manifest = pluginArg.manifest();
        this.beginStringPrefix = ("8=" + manifest.beginString()).getBytes(StandardCharsets.US_ASCII);
        this.applVerId = manifest.applVerId().orElse("").getBytes(StandardCharsets.US_ASCII);
        this.bodyCapacity = manifest.maxBodyBytes() > 0 ? manifest.maxBodyBytes() : 8 * 1024;
        this.state = ThreadLocal.withInitial(() -> new SendState(bodyCapacity, beginStringPrefix, applVerId));
    }

    /// Encodes and sends an `ExecutionReport`.
    ///
    /// @param session the Artio session
    /// @param view the report's content
    /// @return the Aeron position; negative on backpressure/failure; [#ENCODE_FAILED] if the
    ///         plugin could not encode it
    public long sendExecutionReport(final Session session, final OeExecReportView view) {
        return sendExecutionReport(session, view, false);
    }

    /// Encodes and sends an `ExecutionReport`, marked `PossResend=Y` if asked (T-0269: a report of
    /// an event the replaced session process may already have reported, ADR 043).
    ///
    /// @param session the Artio session
    /// @param view the report's content
    /// @param possResend whether to mark the report `PossResend=Y`
    /// @return the Aeron position; negative on backpressure/failure; [#ENCODE_FAILED] if the
    ///         plugin could not encode it
    public long sendExecutionReport(final Session session, final OeExecReportView view, final boolean possResend) {
        SendState s = state.get();
        s.framer.possResend(possResend);
        try {
            return send(session, s, plugin.encodeExecutionReportBody(view, s.body, 0), MSG_TYPE_EXECUTION_REPORT);
        } finally {
            s.framer.possResend(false);
        }
    }

    /// Encodes and sends an `OrderCancelReject`.
    ///
    /// @param session the Artio session
    /// @param view the reject's content
    /// @return the Aeron position; negative on backpressure/failure; [#ENCODE_FAILED] if the
    ///         plugin could not encode it
    public long sendOrderCancelReject(final Session session, final OeCancelRejectView view) {
        SendState s = state.get();
        return send(session, s, plugin.encodeOrderCancelRejectBody(view, s.body, 0), MSG_TYPE_ORDER_CANCEL_REJECT);
    }

    /// Encodes and sends a `BusinessMessageReject`.
    ///
    /// @param session the Artio session
    /// @param view the reject's content
    /// @return the Aeron position; negative on backpressure/failure; [#ENCODE_FAILED] if the
    ///         plugin could not encode it
    public long sendBusinessReject(final Session session, final OeRejectView view) {
        SendState s = state.get();
        return send(session, s, plugin.encodeBusinessRejectBody(view, s.body, 0),
                MSG_TYPE_BUSINESS_MESSAGE_REJECT);
    }

    private long send(final Session session, final SendState s, final int bodyLength, final long messageType) {
        if (bodyLength <= 0) {
            LOG.error("Order-entry dialect {} could not encode MsgType={} for session={}",
                    plugin.manifest().formatId(), (char) messageType, session.compositeKey());
            return ENCODE_FAILED;
        }
        CompositeKey key = session.compositeKey();
        s.bodyLength = bodyLength;
        s.senderLength = ascii(key.localCompId(), s.sender);
        s.targetLength = ascii(key.remoteCompId(), s.target);
        return SessionOutboundWriter.sendNextInSequence(session, s, messageType);
    }

    private static int ascii(final String value, final byte[] into) {
        final int n = Math.min(value.length(), into.length);
        for (int i = 0; i < n; i++) {
            into[i] = (byte) value.charAt(i);
        }
        return n;
    }

    /// One thread's reusable buffers; also the frame handed to [SessionOutboundWriter].
    private static final class SendState implements SessionOutboundWriter.SequencedFrame {
        private static final int COMP_ID_CAPACITY = 256;

        private final byte[] body;
        private final byte[] sender = new byte[COMP_ID_CAPACITY];
        private final byte[] target = new byte[COMP_ID_CAPACITY];
        private final OeArtioFixFramer framer;
        private final byte[] beginStringPrefix;
        private final byte[] applVerId;
        private int bodyLength;
        private int senderLength;
        private int targetLength;

        SendState(final int bodyCapacity, final byte[] beginStringPrefixArg, final byte[] applVerIdArg) {
            this.body = new byte[bodyCapacity];
            this.framer = new OeArtioFixFramer(bodyCapacity + FRAME_OVERHEAD_BYTES + 2 * COMP_ID_CAPACITY);
            this.beginStringPrefix = beginStringPrefixArg;
            this.applVerId = applVerIdArg;
        }

        @Override
        public void frame(final int seqNum) {
            framer.frame(body, 0, bodyLength, sender, 0, senderLength, target, 0, targetLength,
                    beginStringPrefix, applVerId, 0, applVerId.length, seqNum, RealTime.millis());
        }

        @Override
        public DirectBuffer buffer() {
            return framer.buffer();
        }

        @Override
        public int offset() {
            return framer.frameOffset();
        }

        @Override
        public int length() {
            return framer.frameLength();
        }
    }
}
