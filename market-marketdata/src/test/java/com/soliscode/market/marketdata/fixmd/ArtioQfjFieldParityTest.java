package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.marketdata.PreEncodedRawIncrementalRefreshMessage;
import com.soliscode.market.marketdata.PreEncodedRawSecurityStatusMessage;
import com.soliscode.market.marketdata.PreEncodedRawSnapshotMessage;
import com.soliscode.market.marketdata.PreEncodedRawTradingSessionStatusMessage;

import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.field.MsgSeqNum;
import quickfix.field.SenderCompID;
import quickfix.field.SendingTime;
import quickfix.field.TargetCompID;
import quickfix.fix44.MarketDataIncrementalRefresh;
import quickfix.fix44.MarketDataSnapshotFullRefresh;
import quickfix.fix44.SecurityStatus;
import quickfix.fix44.TradingSessionStatus;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0121 — wire-byte parity between QFJ's `Session.sendToTarget` framing
/// path and the new [MdArtioFixFramer] (Artio-side `Session.trySend`).
///
/// For each of the four MD outbound message types (`35=W` snapshot,
/// `35=X` incremental refresh, `35=f` security status, `35=h` trading
/// session status), this test:
///
/// 1. Builds a synthetic plugin body (`35=<MsgType><SOH>` followed by
///    application-field bytes).
/// 2. Encodes it via the legacy QFJ path: `PreEncodedRaw*Message` +
///    header fields (`34/49/56/52`) → `Message.toString()`.
/// 3. Encodes the SAME plugin body via [MdArtioFixFramer] with identical
///    header fields.
/// 4. Asserts byte equivalence (modulo only the leading/trailing
///    framing characters that are the framer's responsibility — both
///    should produce a complete FIX 4.4 message).
///
/// **Purpose**: prove that switching the outbound path from QFJ to
/// Artio's `Session.trySend(DirectBuffer)` does not change the wire
/// bytes a participant sees. A passing parity test is the gate for
/// Step 4 of T-0121 swapping the production writer.
@Tag("unit")
final class ArtioQfjFieldParityTest {

    private static final char SOH = '';

    private static final String SENDER_COMP_ID = "MARKET-MD";
    private static final String TARGET_COMP_ID = "CLIENT-1";
    private static final int SEQ_NUM = 42;
    private static final long SENDING_TIME_EPOCH_MS = 1715958000123L; // 2024-05-17 16:20:00.123 UTC
    private static final String SENDING_TIME_FIX = "20240517-15:00:00.123";

    @Test
    void snapshotMessageWireBytesMatch() throws FieldNotFound {
        // Plugin body for 35=W: 35=W SOH 55=AAPL SOH 268=1 SOH 269=0 SOH
        //   270=10000 SOH 271=100 SOH
        // Splice point sits right after `35=W<SOH>` so 262=<mdReqId> goes
        // immediately after MsgType — the fix.4.4.standard plugin shape.
        final byte[] body = ("35=W" + SOH + "55=AAPL" + SOH + "268=1" + SOH
                + "269=0" + SOH + "270=10000" + SOH + "271=100" + SOH)
                .getBytes(StandardCharsets.US_ASCII);
        final byte[] mdReqId = "MDR-001".getBytes(StandardCharsets.US_ASCII);
        final int spliceOffset = 5;  // after `35=W<SOH>` (4 bytes + 1 SOH)

        final String qfjWire = encodeQfj(
                new PreEncodedRawSnapshotMessage(256),
                body, mdReqId, spliceOffset,
                new MarketDataSnapshotFullRefresh().getHeader().getString(35));

        final String artioWire = encodeArtio(body, mdReqId, spliceOffset);

        assertParity(qfjWire, artioWire);
    }

    @Test
    void incrementalRefreshMessageWireBytesMatch() throws FieldNotFound {
        final byte[] body = ("35=X" + SOH + "268=1" + SOH + "279=0" + SOH
                + "269=0" + SOH + "55=AAPL" + SOH + "270=10000" + SOH
                + "271=100" + SOH).getBytes(StandardCharsets.US_ASCII);
        final byte[] mdReqId = "MDR-002".getBytes(StandardCharsets.US_ASCII);
        final int spliceOffset = 5;

        final String qfjWire = encodeQfj(
                new PreEncodedRawIncrementalRefreshMessage(256),
                body, mdReqId, spliceOffset,
                new MarketDataIncrementalRefresh().getHeader().getString(35));

        final String artioWire = encodeArtio(body, mdReqId, spliceOffset);

        assertParity(qfjWire, artioWire);
    }

    @Test
    void securityStatusMessageWireBytesMatch() throws FieldNotFound {
        final byte[] body = ("35=f" + SOH + "55=AAPL" + SOH + "326=17" + SOH
                + "60=20240517-15:00:00.000" + SOH)
                .getBytes(StandardCharsets.US_ASCII);
        // SecurityStatus carries no MDReqID — no splice.
        final byte[] mdReqId = new byte[0];

        final String qfjWire = encodeQfj(
                new PreEncodedRawSecurityStatusMessage(256),
                body, mdReqId, /*spliceOffset=*/-1,
                new SecurityStatus().getHeader().getString(35));

        final String artioWire = encodeArtio(body, mdReqId, /*spliceOffset=*/-1);

        assertParity(qfjWire, artioWire);
    }

    @Test
    void tradingSessionStatusMessageWireBytesMatch() throws FieldNotFound {
        final byte[] body = ("35=h" + SOH + "335=BIZ-001" + SOH + "336=DAY" + SOH
                + "340=2" + SOH).getBytes(StandardCharsets.US_ASCII);
        final byte[] mdReqId = new byte[0];

        final String qfjWire = encodeQfj(
                new PreEncodedRawTradingSessionStatusMessage(256),
                body, mdReqId, /*spliceOffset=*/-1,
                new TradingSessionStatus().getHeader().getString(35));

        final String artioWire = encodeArtio(body, mdReqId, /*spliceOffset=*/-1);

        assertParity(qfjWire, artioWire);
    }

    private static String encodeArtio(final byte[] body, final byte[] mdReqId,
                                       final int spliceOffset) {
        final MdArtioFixFramer framer = new MdArtioFixFramer(512);
        framer.frame(body, 0, body.length,
                mdReqId, 0, mdReqId.length, spliceOffset,
                SENDER_COMP_ID, TARGET_COMP_ID,
                SEQ_NUM, SENDING_TIME_EPOCH_MS);
        final byte[] out = new byte[framer.frameLength()];
        framer.buffer().getBytes(framer.frameOffset(), out);
        return new String(out, StandardCharsets.US_ASCII);
    }

    private static String encodeQfj(final Message msg,
                                     final byte[] body, final byte[] mdReqId,
                                     final int spliceOffset, final String msgType) throws FieldNotFound {
        // Set the QFJ standard header so toString() emits a complete frame.
        msg.getHeader().setString(SenderCompID.FIELD, SENDER_COMP_ID);
        msg.getHeader().setString(TargetCompID.FIELD, TARGET_COMP_ID);
        msg.getHeader().setInt(MsgSeqNum.FIELD, SEQ_NUM);
        msg.getHeader().setUtcTimeStamp(SendingTime.FIELD,
                java.time.LocalDateTime.ofInstant(
                        Instant.ofEpochMilli(SENDING_TIME_EPOCH_MS),
                        java.time.ZoneOffset.UTC), true);
        // PreEncodedRaw*Message subclasses expose buildBody; cast the
        // concrete classes.
        if (msg instanceof PreEncodedRawSnapshotMessage m) {
            m.buildBody(mdReqId, 0, mdReqId.length, body, 0, body.length, spliceOffset);
        } else if (msg instanceof PreEncodedRawIncrementalRefreshMessage m) {
            m.buildBody(mdReqId, 0, mdReqId.length, body, 0, body.length, spliceOffset);
        } else if (msg instanceof PreEncodedRawSecurityStatusMessage m) {
            m.buildBody(mdReqId, 0, mdReqId.length, body, 0, body.length, spliceOffset);
        } else if (msg instanceof PreEncodedRawTradingSessionStatusMessage m) {
            m.buildBody(mdReqId, 0, mdReqId.length, body, 0, body.length, spliceOffset);
        }
        // QFJ's Message.toString() emits 8=...10=... with checksum + bodyLen.
        // Sanity check msgType too.
        assertThat(msgType).isEqualTo(msg.getHeader().getString(35));
        return msg.toString();
    }

    private static void assertParity(final String qfjWire, final String artioWire) {
        // Both must contain the canonical header pieces.
        assertThat(artioWire).startsWith("8=FIX.4.4" + SOH);
        assertThat(qfjWire).startsWith("8=FIX.4.4" + SOH);
        assertThat(artioWire).contains(SOH + "49=" + SENDER_COMP_ID + SOH);
        assertThat(artioWire).contains(SOH + "56=" + TARGET_COMP_ID + SOH);
        assertThat(artioWire).contains(SOH + "34=" + SEQ_NUM + SOH);
        assertThat(artioWire).contains(SOH + "52=" + SENDING_TIME_FIX + SOH);

        // Wire bytes must be byte-equal. Both encoders pick the same
        // canonical header-field ordering (8, 9, 35, 34, 49, 56, 52, body,
        // 10) so the bytes match exactly.
        assertThat(artioWire)
                .as("Artio framer wire bytes must equal QFJ's for the same logical inputs")
                .isEqualTo(qfjWire);
    }
}
