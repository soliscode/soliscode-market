/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0231 — a `35=V` naming several symbols reaches the receiver with all of them. Before
/// T-0231 each `Symbol (55)` overwrote the one before and only the last was dispatched.
@Tag("unit")
final class MdArtioSessionHandlerMultiSymbolTest {

    private static final char SOH = (char) 0x01;
    private static final long MSG_TYPE_V = 'V';

    private final Recorder receiver = new Recorder();
    private final MdArtioSessionHandler handler = new MdArtioSessionHandler(receiver);

    @Test
    @DisplayName("a subscribe naming several symbols is dispatched once with all of them")
    void aSubscribeNamingSeveralSymbolsIsDispatchedOnceWithAllOfThem() {
        send(request("REQ-1", '1', null, "AAPL", "MSFT", "GOOG"));

        assertThat(receiver.calls).containsExactly("subscribeAll REQ-1 [AAPL, MSFT, GOOG] noRelatedSym=3");
    }

    @Test
    @DisplayName("a single symbol request takes the single symbol path as before")
    void aSingleSymbolRequestTakesTheSingleSymbolPathAsBefore() {
        send(request("REQ-2", '1', null, "AAPL"));

        assertThat(receiver.calls).containsExactly("subscribe REQ-2 AAPL");
    }

    @Test
    @DisplayName("an unsubscribe naming several symbols is dispatched with all of them")
    void anUnsubscribeNamingSeveralSymbolsIsDispatchedWithAllOfThem() {
        send(request("REQ-3", '2', null, "AAPL", "MSFT"));

        assertThat(receiver.calls).containsExactly("unsubscribeAll REQ-3 [AAPL, MSFT]");
    }

    @Test
    @DisplayName("a replay request naming several symbols is unservable")
    void aReplayRequestNamingSeveralSymbolsIsUnservable() {
        send(request("REQ-4", '1', "1182=5" + SOH + "1183=9" + SOH, "AAPL", "MSFT"));

        assertThat(receiver.calls).containsExactly(
                "unservable REQ-4 tooMany=false A replay request names one instrument");
    }

    @Test
    @DisplayName("a request naming more symbols than are read is unservable not truncated")
    void aRequestNamingMoreSymbolsThanAreReadIsUnservableNotTruncated() {
        String[] symbols = new String[MdArtioSessionHandler.MdRequestOtfAcceptor.MAX_SYMBOLS + 1];
        for (int i = 0; i < symbols.length; i++) {
            symbols[i] = "S" + i;
        }

        send(request("REQ-5", '1', null, symbols));

        assertThat(receiver.calls).containsExactly("unservable REQ-5 tooMany=true Too many symbols in request");
    }

    @Test
    void theDecoderIsResetBetweenRequests() {
        send(request("REQ-6", '1', null, "AAPL", "MSFT"));
        send(request("REQ-7", '1', null, "GOOG"));

        assertThat(receiver.calls).containsExactly(
                "subscribeAll REQ-6 [AAPL, MSFT] noRelatedSym=2", "subscribe REQ-7 GOOG");
    }

    private void send(final byte[] message) {
        Session session = mock(Session.class);
        when(session.id()).thenReturn(7L);
        handler.onMessage(new UnsafeBuffer(message), 0, message.length, 1, session, 0,
                MSG_TYPE_V, 0L, 0L, mock(OnMessageInfo.class));
    }

    private static byte[] request(final String mdReqId, final char subscriptionType, final String extra,
            final String... symbols) {
        StringBuilder body = new StringBuilder()
                .append("35=V").append(SOH).append("34=2").append(SOH)
                .append("49=CLIENT").append(SOH).append("56=MARKET").append(SOH)
                .append("52=20260105-12:00:00.000").append(SOH)
                .append("262=").append(mdReqId).append(SOH)
                .append("263=").append(subscriptionType).append(SOH)
                .append("264=0").append(SOH).append("265=0").append(SOH)
                .append("267=2").append(SOH).append("269=0").append(SOH).append("269=1").append(SOH)
                .append("146=").append(symbols.length).append(SOH);
        for (final String symbol : symbols) {
            body.append("55=").append(symbol).append(SOH);
        }
        if (extra != null) {
            body.append(extra);
        }
        String unchecked = "8=FIX.4.4" + SOH + "9=" + body.length() + SOH + body;
        int sum = 0;
        for (final byte b : unchecked.getBytes(StandardCharsets.US_ASCII)) {
            sum += b & 0xFF;
        }
        return (unchecked + "10=" + String.format("%03d", sum & 0xFF) + SOH).getBytes(StandardCharsets.US_ASCII);
    }

    /// Records each dispatch as one line.
    private static final class Recorder implements MdRequestReceiver {
        private final List<String> calls = new ArrayList<>();

        @Override
        public boolean onSubscribe(final Session session, final byte[] symbolAscii, final int symbolLength,
                final byte[] mdReqIdAscii, final int mdReqIdLength, final boolean incremental,
                final int noRelatedSym) {
            calls.add("subscribe " + text(mdReqIdAscii, mdReqIdLength) + " " + text(symbolAscii, symbolLength));
            return true;
        }

        @Override
        public boolean onSubscribeAll(final Session session, final String[] symbols, final byte[] mdReqIdAscii,
                final int mdReqIdLength, final boolean incremental, final int noRelatedSym,
                final int entryTypes) {
            calls.add("subscribeAll " + text(mdReqIdAscii, mdReqIdLength) + " " + List.of(symbols)
                    + " noRelatedSym=" + noRelatedSym);
            return true;
        }

        @Override
        public void onUnsubscribe(final Session session, final byte[] symbolAscii, final int symbolLength,
                final byte[] mdReqIdAscii, final int mdReqIdLength) {
            calls.add("unsubscribe " + text(mdReqIdAscii, mdReqIdLength) + " " + text(symbolAscii, symbolLength));
        }

        @Override
        public void onUnsubscribeAll(final Session session, final String[] symbols, final byte[] mdReqIdAscii,
                final int mdReqIdLength) {
            calls.add("unsubscribeAll " + text(mdReqIdAscii, mdReqIdLength) + " " + List.of(symbols));
        }

        @Override
        public void onUnservableRequest(final Session session, final byte[] mdReqIdAscii, final int mdReqIdLength,
                final boolean tooManySymbols, final String text) {
            calls.add("unservable " + text(mdReqIdAscii, mdReqIdLength) + " tooMany=" + tooManySymbols + " " + text);
        }

        @Override
        public void onReplayRequest(final Session session, final byte[] symbolAscii, final int symbolLength,
                final byte[] mdReqIdAscii, final int mdReqIdLength, final long fromSeq, final long toSeq) {
            calls.add("replay " + text(mdReqIdAscii, mdReqIdLength));
        }

        @Override
        public void onSessionDisconnect(final Session session) {
        }

        private static String text(final byte[] bytes, final int length) {
            return new String(bytes, 0, length, StandardCharsets.US_ASCII);
        }
    }
}
