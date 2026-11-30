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
import com.soliscode.market.session.fixoe.OeArtioFixFramer;
import com.soliscode.market.session.fixoe.OeSessionDialects.Dialect;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

/// T-0181 (Feature 040 Rule NEG-4, F-038 Rule DIC-4): on an order-entry session bound to a FIXT.1.1
/// dialect, an application message whose header `ApplVerID (1128)` is not the dialect's is answered
/// with a session `Reject (35=3)`, `RefTagID (371) = 1128`, `SessionRejectReason (373) = 18`
/// (InvalidUnsupportedApplicationVersion), and dropped. A session of a non-FIXT dialect is never
/// checked: reason 18 is FIXT.1.1's. The pattern of the market-data `MdApplVerIdValidator`.
///
/// Thread safety: the order-entry library poll thread only; the buffers are reused.
final class OeApplVerIdValidator implements SessionOutboundWriter.SequencedFrame {

    private static final Logger LOG = LoggerFactory.getLogger(OeApplVerIdValidator.class);

    private static final long MSG_TYPE_REJECT = '3';
    private static final byte[] REJECT_HEAD = "35=3\u000145=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] REJECT_TAIL = "\u0001371=1128\u0001373=18\u000158=Unsupported ApplVerID\u0001"
            .getBytes(StandardCharsets.US_ASCII);
    private static final int COMP_ID_CAPACITY = 256;

    private final byte[] body = new byte[REJECT_HEAD.length + 11 + REJECT_TAIL.length];
    private final byte[] sender = new byte[COMP_ID_CAPACITY];
    private final byte[] target = new byte[COMP_ID_CAPACITY];
    private final OeArtioFixFramer framer = new OeArtioFixFramer(1024);
    private Dialect dialect;
    private int bodyLength;
    private int senderLength;
    private int targetLength;

    /// Creates the validator; `initial` is replaced by each check's dialect.
    ///
    /// @param initial any dialect
    OeApplVerIdValidator(final Dialect initial) {
        this.dialect = initial;
    }

    /// Checks a message's `ApplVerID`, and rejects it if it is unsupported.
    ///
    /// @param session the session it came on
    /// @param bound the session's dialect
    /// @param context the message's pre-scan, which holds its `ApplVerID`
    /// @return `true` to go on with the message; `false` if it was rejected
    boolean accept(final Session session, final Dialect bound, final InboundOrderContext context) {
        if (!bound.isFixt() || !context.applVerIdDiffers(bound.applVerId())) {
            return true;
        }
        LOG.warn("DIC-4: rejecting unsupported per-message ApplVerID '{}' (dialect {} supports '{}'): session={}",
                new String(context.applVerId, 0, context.applVerIdLength, StandardCharsets.US_ASCII),
                bound.formatId(), new String(bound.applVerId(), StandardCharsets.US_ASCII), session.compositeKey());
        dialect = bound;
        // The refused message's own number: one held after a stall is behind the session's.
        bodyLength = body(context.msgSeqNum > 0 ? context.msgSeqNum : session.lastReceivedMsgSeqNum());
        CompositeKey key = session.compositeKey();
        senderLength = ascii(key.localCompId(), sender);
        targetLength = ascii(key.remoteCompId(), target);
        long position = SessionOutboundWriter.sendNextInSequence(session, this, MSG_TYPE_REJECT);
        if (position < 0L) {
            LOG.warn("DIC-4 reject not sent (position={}): session={}", position, session.compositeKey());
        }
        return false;
    }

    /// Writes `35=3|45=<refSeqNum>|371=1128|373=18|58=Unsupported ApplVerID|`.
    private int body(final int refSeqNum) {
        System.arraycopy(REJECT_HEAD, 0, body, 0, REJECT_HEAD.length);
        byte[] ref = Integer.toString(refSeqNum).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(ref, 0, body, REJECT_HEAD.length, ref.length);
        int pos = REJECT_HEAD.length + ref.length;
        System.arraycopy(REJECT_TAIL, 0, body, pos, REJECT_TAIL.length);
        return pos + REJECT_TAIL.length;
    }

    private static int ascii(final String value, final byte[] into) {
        final int n = Math.min(value.length(), into.length);
        for (int i = 0; i < n; i++) {
            into[i] = (byte) value.charAt(i);
        }
        return n;
    }

    @Override
    public void frame(final int seqNum) {
        byte[] applVerId = dialect.applVerId();
        framer.frame(body, 0, bodyLength, sender, 0, senderLength, target, 0, targetLength,
                dialect.beginStringPrefix(), applVerId, 0, applVerId.length, seqNum, RealTime.millis());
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
