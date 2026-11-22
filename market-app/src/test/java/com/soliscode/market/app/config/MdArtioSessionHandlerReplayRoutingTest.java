/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0175 — verifies [MdArtioSessionHandler] decodes an inbound FIX 5.0
/// `35=BW ApplicationMessageRequest` and routes it through
/// [MdRequestReceiver#onApplicationMessageRequest] with the recovery range +
/// symbol + `ApplReqID`, distinct from the `35=V` subscribe/replay path.
final class MdArtioSessionHandlerReplayRoutingTest {

    private static final char SOH = (char) 0x01;
    /// `MsgType (35) = BW` packed little-endian, as Artio supplies `messageType`.
    private static final long MSG_TYPE_BW = 'B' | ('W' << 8);

    @Test
    void applicationMessageRequestRoutesWithRangeSymbolAndReqId() {
        final CapturingReceiver receiver = new CapturingReceiver();
        final MdArtioSessionHandler handler = new MdArtioSessionHandler(receiver);

        final byte[] msg = bw("AR-1", "AAPL", "5", "8");
        handler.onMessage(new UnsafeBuffer(msg), 0, msg.length, 1, session(), 0,
                MSG_TYPE_BW, 0L, 0L, mock(OnMessageInfo.class));

        assertThat(receiver.applReqCount).as("35=BW routed to onApplicationMessageRequest").isEqualTo(1);
        assertThat(receiver.subscribeCount).as("not treated as a subscribe").isZero();
        assertThat(receiver.lastSymbol).isEqualTo("AAPL");
        assertThat(receiver.lastApplReqId).isEqualTo("AR-1");
        assertThat(receiver.lastFrom).isEqualTo(5L);
        assertThat(receiver.lastTo).isEqualTo(8L);
    }

    @Test
    void applicationMessageRequestWithMissingRangeIsDropped() {
        final CapturingReceiver receiver = new CapturingReceiver();
        final MdArtioSessionHandler handler = new MdArtioSessionHandler(receiver);

        // No 1182/1183 — malformed for a retransmission; dropped.
        final byte[] msg = bw("AR-2", "AAPL", null, null);
        handler.onMessage(new UnsafeBuffer(msg), 0, msg.length, 1, session(), 0,
                MSG_TYPE_BW, 0L, 0L, mock(OnMessageInfo.class));

        assertThat(receiver.applReqCount).isZero();
    }

    private static Session session() {
        final Session session = mock(Session.class);
        when(session.id()).thenReturn(7L);
        return session;
    }

    /// Builds a `35=BW` frame; omits `1182`/`1183` when `from`/`to` are null.
    private static byte[] bw(final String applReqId, final String symbol,
                             final @Nullable String from, final @Nullable String to) {
        // T-0177: spec-accurate 35=BW — the instrument rides as RefApplID(1355)
        // inside the NoApplIDs(1351) group, with the range as 1182/1183.
        final StringBuilder body = new StringBuilder()
                .append("35=BW").append(SOH)
                .append("34=3").append(SOH)
                .append("49=CLIENT").append(SOH)
                .append("56=MARKET").append(SOH)
                .append("52=20260611-00:00:00.000").append(SOH)
                .append("1346=").append(applReqId).append(SOH)
                .append("1347=0").append(SOH)
                .append("1351=1").append(SOH)
                .append("1355=").append(symbol).append(SOH);
        if (from != null && to != null) {
            body.append("1182=").append(from).append(SOH)
                .append("1183=").append(to).append(SOH);
        }
        final String preamble = "8=FIXT.1.1" + SOH + "9=" + body.length() + SOH;
        final String unchecked = preamble + body;
        int sum = 0;
        for (final byte b : unchecked.getBytes(StandardCharsets.US_ASCII)) {
            sum += b & 0xFF;
        }
        final String frame = unchecked + "10=" + String.format("%03d", sum & 0xFF) + SOH;
        return frame.getBytes(StandardCharsets.US_ASCII);
    }

    /// Counting [MdRequestReceiver]; records the most recent
    /// `onApplicationMessageRequest` arguments.
    private static final class CapturingReceiver implements MdRequestReceiver {
        private int subscribeCount;
        private int applReqCount;
        private @Nullable String lastSymbol;
        private @Nullable String lastApplReqId;
        private long lastFrom;
        private long lastTo;

        @Override
        public boolean onSubscribe(final Session session,
                                   final byte[] symbolAscii, final int symbolLength,
                                   final byte[] mdReqIdAscii, final int mdReqIdLength,
                                   final boolean incremental, final int noRelatedSym) {
            subscribeCount++;
            return true;
        }

        @Override
        public void onUnsubscribe(final Session session,
                                  final byte[] symbolAscii, final int symbolLength,
                                  final byte[] mdReqIdAscii, final int mdReqIdLength) {
        }

        @Override
        public void onReplayRequest(final Session session,
                                    final byte[] symbolAscii, final int symbolLength,
                                    final byte[] mdReqIdAscii, final int mdReqIdLength,
                                    final long fromSeq, final long toSeq) {
        }

        @Override
        public void onApplicationMessageRequest(final Session session,
                                                final byte[] symbolAscii, final int symbolLength,
                                                final byte[] applReqIdAscii, final int applReqIdLength,
                                                final long fromSeq, final long toSeq) {
            applReqCount++;
            lastSymbol = new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII);
            lastApplReqId = new String(applReqIdAscii, 0, applReqIdLength, StandardCharsets.US_ASCII);
            lastFrom = fromSeq;
            lastTo = toSeq;
        }

        @Override
        public void onSessionDisconnect(final Session session) {
        }
    }
}
