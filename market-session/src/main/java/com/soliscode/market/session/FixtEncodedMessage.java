/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.agrona.DirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;
import com.soliscode.market.session.fixoe.OeArtioFixFramer;
import com.soliscode.market.session.fixoe.OeSessionDialects.Dialect;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// T-0182 (Feature 040 §6.2): a message of a generated FIX 4.4 encoder, sent on a FIXT.1.1 order-entry
/// session. It is encoded with a stand-in header. The body after that header is adapted to FIX 5.0
/// SP2, and framed with the session's `BeginString` and `ApplVerID` once its number is known.
///
/// Only two messages are adapted. The others' fields, and their order in groups, are SP2's already:
/// - `SecurityList (35=y)`: in an entry, `MinPriceIncrement (969)` is in its place in the Instrument,
///   then come `RoundLot (561)` and `Currency (15)`. The body's size does not change.
/// - `SecurityDefinition (35=d)`: as an entry, without `RoundLot`, which SP2 has only in a group the
///   venue does not send.
///
/// It allocates: order reports do not go this way.
///
/// Thread safety: not thread-safe. [OeOutboundSender] has one for each thread.
final class FixtEncodedMessage implements SessionOutboundWriter.SequencedFrame {

    private static final Logger LOG = LoggerFactory.getLogger(FixtEncodedMessage.class);

    private static final char SOH = '\u0001';
    private static final byte[] STAND_IN_TIME = "20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII);
    private static final String HEADER_END = SOH + "52=20260101-00:00:00.000" + SOH;
    private static final String SYMBOL = "55=";
    private static final String CURRENCY = "15=";
    private static final String ROUND_LOT = "561=";
    private static final String MIN_PRICE_INCREMENT = "969=";
    /// The one Instrument field the venue writes that comes after 969 in SP2: `CouponRate`.
    private static final String AFTER_MIN_PRICE_INCREMENT = "223=";
    /// Room for the frame around a body, its CompIDs aside.
    private static final int FRAME_BYTES = 128;

    private final int sessionBufferBytes;
    private final MutableAsciiBuffer scratch;
    private final OeArtioFixFramer framer;
    private byte[] body = new byte[0];
    private byte[] sender = new byte[0];
    private byte[] target = new byte[0];
    private byte[] beginStringPrefix = new byte[0];
    private byte[] applVerId = new byte[0];

    /// Creates one with its buffers.
    ///
    /// @param sessionBufferBytesArg the session buffer's size, the largest message sent
    FixtEncodedMessage(final int sessionBufferBytesArg) {
        this.sessionBufferBytes = sessionBufferBytesArg;
        this.scratch = new MutableAsciiBuffer(new byte[sessionBufferBytesArg]);
        this.framer = new OeArtioFixFramer(sessionBufferBytesArg + FRAME_BYTES);
    }

    /// Encodes, adapts and sends a message.
    ///
    /// @param session the session
    /// @param encoder the message, whose header is replaced
    /// @param dialect the session's dialect, a FIXT.1.1 one
    /// @return Artio's position; negative on failure, [SessionOutboundWriter#MESSAGE_TOO_LARGE] among them
    long send(final Session session, final Encoder encoder, final Dialect dialect) {
        CompositeKey key = session.compositeKey();
        sender = key.localCompId().getBytes(StandardCharsets.US_ASCII);
        target = key.remoteCompId().getBytes(StandardCharsets.US_ASCII);
        beginStringPrefix = dialect.beginStringPrefix();
        applVerId = dialect.applVerId();
        encoder.header().beginString(dialect.beginString()).senderCompID("S").targetCompID("T").msgSeqNum(1)
                .sendingTime(STAND_IN_TIME);
        try {
            long result = encoder.encode(scratch, 0);
            byte[] encoded = new byte[Encoder.length(result)];
            scratch.getBytes(Encoder.offset(result), encoded);
            body = adapt(new String(encoded, StandardCharsets.ISO_8859_1)).getBytes(StandardCharsets.ISO_8859_1);
        } catch (final IndexOutOfBoundsException e) {
            return tooLarge(session, encoder);
        }
        // Checked here: under the send lock, a frame too large for its buffer would be thrown.
        if (body.length + sender.length + target.length + FRAME_BYTES > sessionBufferBytes) {
            return tooLarge(session, encoder);
        }
        return SessionOutboundWriter.sendNextInSequence(session, this, encoder.messageType());
    }

    private static long tooLarge(final Session session, final Encoder encoder) {
        LOG.error("Message not sent, too large for the session buffer: session={} message={}", session.id(),
                encoder.getClass().getSimpleName());
        return SessionOutboundWriter.MESSAGE_TOO_LARGE;
    }

    /// The message's type and its fields after the header, as SP2 has them, without the trailer.
    private static String adapt(final String message) {
        int type = message.indexOf(SOH + "35=") + 1;
        String msgType = message.substring(type, message.indexOf(SOH, type) + 1);
        int start = message.indexOf(HEADER_END) + HEADER_END.length();
        String fields = message.substring(start, message.lastIndexOf(SOH + "10=") + 1);
        return msgType + switch (msgType) {
            case "35=y" + SOH -> instruments(fields, true);
            case "35=d" + SOH -> instruments(fields, false);
            default -> fields;
        };
    }

    /// Adapts each instrument: `Symbol (55)` and what follows it, up to the next one.
    private static String instruments(final String fields, final boolean withRoundLot) {
        StringBuilder adapted = new StringBuilder(fields.length());
        List<String> entry = new ArrayList<>();
        for (final String field : fields.split(String.valueOf(SOH), -1)) {
            if (field.startsWith(SYMBOL)) {
                append(adapted, entry, withRoundLot);
                entry.clear();
            }
            if (!field.isEmpty()) {
                entry.add(field);
            }
        }
        append(adapted, entry, withRoundLot);
        return adapted.toString();
    }

    private static void append(final StringBuilder to, final List<String> fields, final boolean withRoundLot) {
        List<String> entry = new ArrayList<>(fields);
        String increment = take(entry, MIN_PRICE_INCREMENT);
        String roundLot = take(entry, ROUND_LOT);
        String currency = take(entry, CURRENCY);
        if (!increment.isEmpty()) {
            int at = 0;
            while (at < entry.size() && !entry.get(at).startsWith(AFTER_MIN_PRICE_INCREMENT)) {
                at++;
            }
            entry.add(at, increment);
        }
        if (withRoundLot && !roundLot.isEmpty()) {
            entry.add(roundLot);
        }
        if (!currency.isEmpty()) {
            entry.add(currency);
        }
        entry.forEach(field -> to.append(field).append(SOH));
    }

    private static String take(final List<String> fields, final String tag) {
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).startsWith(tag)) {
                return fields.remove(i);
            }
        }
        return "";
    }

    @Override
    public void frame(final int seqNum) {
        framer.frame(body, 0, body.length, sender, 0, sender.length, target, 0, target.length, beginStringPrefix,
                applVerId, 0, applVerId.length, seqNum, RealTime.millis());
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
