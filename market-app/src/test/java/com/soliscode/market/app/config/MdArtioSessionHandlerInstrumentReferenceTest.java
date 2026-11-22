/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.InstrumentDiscovery;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Feature 041 (T-0294) on the FIX market-data port: a `MarketDataRequest` may name its instrument
/// by `SecurityID (48)` and `SecurityIDSource (22)` (RD-4), and `SecurityListRequest (35=x)` and
/// `SecurityDefinitionRequest (35=c)` are answered (RD-6), each gated by the feature catalog (RD-7).
@Tag("unit")
final class MdArtioSessionHandlerInstrumentReferenceTest {

    private static final char SOH = (char) 0x01;
    private static final String CUSIP = "91282CJL6";

    private final InMemoryInstrumentService instruments = new InMemoryInstrumentService();
    private final Recorder receiver = new Recorder();
    private final List<Encoder> sent = new ArrayList<>();
    private Session session;

    @BeforeEach
    void setUp() {
        instruments.applyInstrumentCreated(new Instrument(1, "AAPL", PriceScale.parse("0.01"), 0L, 0L, 100L, 0L,
                TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L), Principal.SYSTEM);
        instruments.applyInstrumentCreated(new Instrument(2, "UST10Y", PriceScale.parse("0.00390625"), 0L, 0L,
                1_000L, 0L, TradingMode.BOTH, 1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L,
                InstrumentConfigOverrides.NONE, new InstrumentReference("TNOTE", CUSIP, SecurityIdSource.CUSIP,
                        new BigDecimal("4.5"), LocalDate.of(2033, 11, 15), LocalDate.of(2023, 11, 15), "USD")),
                Principal.SYSTEM);
        session = mock(Session.class);
        when(session.id()).thenReturn(7L);
        when(session.beginString()).thenReturn("FIX.4.4");
    }

    private MdArtioSessionHandler handler(final MarketFeatureSet features) {
        MdInstrumentDiscoveryResponder discovery = new MdInstrumentDiscoveryResponder(
                new InstrumentDiscovery(instruments), features, (s, encoder) -> {
                    sent.add(encoder);
                    return 1L;
                });
        return new MdArtioSessionHandler(receiver, null, null, List.of(), instruments, discovery);
    }

    // ------------------------------------------------------------------
    // RD-4: MarketDataRequest by SecurityID
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a request by security id is served as the instruments symbol")
    void aRequestBySecurityIdIsServedAsTheInstrumentsSymbol() {
        send(handler(allEnabled()), 'V', request("REQ-1", '1', "48=" + CUSIP + "|22=1|"));

        assertThat(receiver.calls).containsExactly("subscribe REQ-1 UST10Y");
    }

    @Test
    @DisplayName("a request by the symbol and its security id is served")
    void aRequestByTheSymbolAndItsSecurityIdIsServed() {
        send(handler(allEnabled()), 'V', request("REQ-2", '1', "55=UST10Y|48=" + CUSIP + "|22=1|"));

        assertThat(receiver.calls).containsExactly("subscribe REQ-2 UST10Y");
    }

    @Test
    @DisplayName("several entries by symbol and by security id are served together")
    void severalEntriesBySymbolAndBySecurityIdAreServedTogether() {
        send(handler(allEnabled()), 'V', request("REQ-3", '1', "55=AAPL|55=UST10Y|48=" + CUSIP + "|22=1|"));

        assertThat(receiver.calls).containsExactly("subscribeAll REQ-3 [AAPL, UST10Y]");
    }

    @Test
    @DisplayName("an unsubscribe by security id is dispatched with the symbol")
    void anUnsubscribeBySecurityIdIsDispatchedWithTheSymbol() {
        send(handler(allEnabled()), 'V', request("REQ-4", '2', "48=" + CUSIP + "|22=1|"));

        assertThat(receiver.calls).containsExactly("unsubscribe REQ-4 UST10Y");
    }

    @Test
    @DisplayName("an unknown security id is refused as an unknown instrument")
    void anUnknownSecurityIdIsRefusedAsAnUnknownInstrument() {
        send(handler(allEnabled()), 'V', request("REQ-5", '1', "48=000000000|22=1|"));

        assertThat(receiver.calls).containsExactly(
                "refused REQ-5 unknown=true Unknown SecurityID 000000000 (SecurityIDSource 1)");
    }

    @Test
    @DisplayName("a security id of another instrument than the symbol is refused")
    void aSecurityIdOfAnotherInstrumentThanTheSymbolIsRefused() {
        send(handler(allEnabled()), 'V', request("REQ-6", '1', "55=AAPL|48=" + CUSIP + "|22=1|"));

        assertThat(receiver.calls).containsExactly(
                "refused REQ-6 unknown=true SecurityID " + CUSIP + " (SecurityIDSource 1) is not Symbol AAPL");
    }

    @Test
    @DisplayName("a security id without its source is refused")
    void aSecurityIdWithoutItsSourceIsRefused() {
        send(handler(allEnabled()), 'V', request("REQ-7", '1', "48=" + CUSIP + "|"));

        assertThat(receiver.calls).containsExactly(
                "refused REQ-7 unknown=false SecurityID requires SecurityIDSource");
    }

    @Test
    @DisplayName("a request by symbol only is unchanged")
    void aRequestBySymbolOnlyIsUnchanged() {
        send(handler(allEnabled()), 'V', request("REQ-8", '1', "55=AAPL|"));

        assertThat(receiver.calls).containsExactly("subscribe REQ-8 AAPL");
    }

    // ------------------------------------------------------------------
    // RD-6 / RD-7: discovery on the market-data port
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a security list request is answered with every instrument")
    void aSecurityListRequestIsAnsweredWithEveryInstrument() {
        send(handler(allEnabled()), 'x', message("x", "320=L-1|559=4|"));

        assertThat(sent).hasSize(1);
        String y = encoded(sent.get(0));
        assertThat(y).startsWith("8=FIX.4.4|").contains("|35=y|").contains("|320=L-1|").contains("|560=0|")
                .contains("|55=AAPL|").contains("|55=UST10Y|48=" + CUSIP + "|22=1|167=TNOTE|")
                .contains("|969=0.00390625|");
        assertThat(receiver.calls).isEmpty();
    }

    @Test
    @DisplayName("a security definition request is answered for the instrument it names")
    void aSecurityDefinitionRequestIsAnsweredForTheInstrumentItNames() {
        send(handler(allEnabled()), 'c', message("c", "320=D-1|321=0|48=" + CUSIP + "|22=1|"));

        String d = encoded(sent.get(0));
        assertThat(d).contains("|35=d|").contains("|320=D-1|").contains("|323=1|").contains("|55=UST10Y|")
                .contains("|223=4.5|");
    }

    @Test
    @DisplayName("a security definition request for an unknown instrument is answered cannot match")
    void aSecurityDefinitionRequestForAnUnknownInstrumentIsAnsweredCannotMatch() {
        send(handler(allEnabled()), 'c', message("c", "320=D-2|321=0|55=NOPE|"));

        assertThat(encoded(sent.get(0))).contains("|35=d|").contains("|323=6|");
    }

    @Test
    @DisplayName("a disabled security list request is refused with a business message reject")
    void aDisabledSecurityListRequestIsRefusedWithABusinessMessageReject() {
        send(handler(MarketFeatureSet.empty()), 'x', message("x", "320=L-2|559=4|"));

        String j = encoded(sent.get(0));
        assertThat(j).contains("|35=j|").contains("|372=x|").contains("|380=3|")
                .contains("|58=Feature CROSS_AND_MULTILEG.SECURITY_LIST_REQUEST is not enabled at this venue|");
    }

    @Test
    @DisplayName("a disabled security definition request is refused while the list is answered")
    void aDisabledSecurityDefinitionRequestIsRefusedWhileTheListIsAnswered() {
        MarketFeatureSet listOnly = features(EnumSet.of(CrossMultilegFeature.SECURITY_LIST_REQUEST));
        MdArtioSessionHandler handler = handler(listOnly);

        send(handler, 'c', message("c", "320=D-3|321=0|55=AAPL|"));
        send(handler, 'x', message("x", "320=L-3|559=4|"));

        assertThat(encoded(sent.get(0))).contains("|35=j|").contains("|372=c|").contains("|380=3|");
        assertThat(encoded(sent.get(1))).contains("|35=y|");
    }

    @Test
    @DisplayName("on a fixt 11 session the answer carries the fixt begin string")
    void onAFixt11SessionTheAnswerCarriesTheFixtBeginString() {
        when(session.beginString()).thenReturn("FIXT.1.1");

        send(handler(allEnabled()), 'x', message("x", "320=L-4|559=4|"));

        assertThat(encoded(sent.get(0))).startsWith("8=FIXT.1.1|").contains("|35=y|");
    }

    /// T-0343: a list too large for one message is sent as fragments, every one of them, each
    /// with the session's BeginString; together they hold every instrument.
    @Test
    @DisplayName("a large security list is sent as fragments holding every instrument")
    void aLargeSecurityListIsSentAsFragmentsHoldingEveryInstrument() {
        when(session.beginString()).thenReturn("FIXT.1.1");
        addInstruments(1_200);

        send(handler(allEnabled()), 'x', message("x", "320=L-6|559=4|"));

        assertThat(sent).hasSizeGreaterThan(1);
        int symbols = 0;
        for (int i = 0; i < sent.size(); i++) {
            String y = encoded(sent.get(i));
            assertThat(y).startsWith("8=FIXT.1.1|").contains("|35=y|").contains("|320=L-6|")
                    .contains("|393=1202|").contains(i + 1 < sent.size() ? "|893=N|" : "|893=Y|");
            symbols += y.split("\\|55=", -1).length - 1;
        }
        assertThat(symbols).isEqualTo(1_202);
    }

    /// T-0343: a fragment not sent ends the answer; the later ones are not sent out of turn.
    @Test
    @DisplayName("a fragment not sent ends the answer")
    void aFragmentNotSentEndsTheAnswer() {
        addInstruments(1_200);
        MdInstrumentDiscoveryResponder discovery = new MdInstrumentDiscoveryResponder(
                new InstrumentDiscovery(instruments), allEnabled(), (s, encoder) -> {
                    sent.add(encoder);
                    return -100L;
                });
        MdArtioSessionHandler handler = new MdArtioSessionHandler(receiver, null, null, List.of(), instruments,
                discovery);

        send(handler, 'x', message("x", "320=L-7|559=4|"));

        assertThat(sent).hasSize(1);
    }

    /// T-0343: a request that fails is logged, never thrown to the market-data library's poller.
    @Test
    @DisplayName("a send that throws is not thrown to the poller")
    void aSendThatThrowsIsNotThrownToThePoller() {
        MdInstrumentDiscoveryResponder discovery = new MdInstrumentDiscoveryResponder(
                new InstrumentDiscovery(instruments), allEnabled(), (s, encoder) -> {
                    throw new IndexOutOfBoundsException("index=16384");
                });
        MdArtioSessionHandler handler = new MdArtioSessionHandler(receiver, null, null, List.of(), instruments,
                discovery);

        send(handler, 'x', message("x", "320=L-8|559=4|"));

        assertThat(receiver.calls).isEmpty();
    }

    private void addInstruments(final int count) {
        for (int id = 3; id < 3 + count; id++) {
            instruments.applyInstrumentCreated(new Instrument(id, "SYM" + id, PriceScale.parse("0.01"), 0L, 0L,
                    100L, 0L, TradingMode.ORDER, 1L, 0L, false, null, 0, 0L, false, false, "DEFAULT", 0L, 0L,
                    InstrumentConfigOverrides.NONE, new InstrumentReference("CS", String.format("US%010d", id),
                            SecurityIdSource.ISIN, null, null, null, "USD")), Principal.SYSTEM);
        }
    }

    @Test
    @DisplayName("without discovery the requests are ignored as before")
    void withoutDiscoveryTheRequestsAreIgnoredAsBefore() {
        MdArtioSessionHandler plain = new MdArtioSessionHandler(receiver);

        send(plain, 'x', message("x", "320=L-5|559=4|"));

        assertThat(sent).isEmpty();
        assertThat(receiver.calls).isEmpty();
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static MarketFeatureSet allEnabled() {
        return features(EnumSet.allOf(CrossMultilegFeature.class));
    }

    private static MarketFeatureSet features(final Set<CrossMultilegFeature> crossAndMultileg) {
        return new MarketFeatureSet(EnumSet.noneOf(OrderTypeFeature.class), EnumSet.noneOf(TifFeature.class),
                EnumSet.noneOf(SideFeature.class), EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.noneOf(ExecInstFeature.class), EnumSet.noneOf(MassOpFeature.class),
                EnumSet.noneOf(QuoteFeature.class), crossAndMultileg, EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class), EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class), EnumSet.noneOf(AuxChannelFeature.class));
    }

    private void send(final MdArtioSessionHandler handler, final char msgType, final byte[] message) {
        handler.onMessage(new UnsafeBuffer(message), 0, message.length, 1, session, 0,
                msgType, 0L, 0L, mock(OnMessageInfo.class));
    }

    private static String encoded(final Encoder encoder) {
        encoder.header().senderCompID("MARKET").targetCompID("CLIENT").msgSeqNum(2)
                .sendingTime("20260105-12:00:00.000".getBytes(StandardCharsets.US_ASCII));
        MutableAsciiBuffer out = new MutableAsciiBuffer(new byte[16 * 1024]);
        long result = encoder.encode(out, 0);
        return out.getAscii(Encoder.offset(result), Encoder.length(result)).replace(SOH, '|');
    }

    private static byte[] request(final String mdReqId, final char subscriptionType, final String entries) {
        return message("V", "262=" + mdReqId + "|263=" + subscriptionType + "|264=0|265=0|267=2|269=0|269=1|"
                + "146=1|" + entries);
    }

    private static byte[] message(final String msgType, final String fields) {
        String body = "35=" + msgType + SOH + "34=2" + SOH + "49=CLIENT" + SOH + "56=MARKET" + SOH
                + "52=20260105-12:00:00.000" + SOH + fields.replace('|', SOH);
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
        public boolean onSubscribe(final Session s, final byte[] symbolAscii, final int symbolLength,
                final byte[] mdReqIdAscii, final int mdReqIdLength, final boolean incremental,
                final int noRelatedSym) {
            calls.add("subscribe " + text(mdReqIdAscii, mdReqIdLength) + " " + text(symbolAscii, symbolLength));
            return true;
        }

        @Override
        public boolean onSubscribeAll(final Session s, final String[] symbols, final byte[] mdReqIdAscii,
                final int mdReqIdLength, final boolean incremental, final int noRelatedSym,
                final int entryTypes) {
            calls.add("subscribeAll " + text(mdReqIdAscii, mdReqIdLength) + " " + List.of(symbols));
            return true;
        }

        @Override
        public void onUnsubscribe(final Session s, final byte[] symbolAscii, final int symbolLength,
                final byte[] mdReqIdAscii, final int mdReqIdLength) {
            calls.add("unsubscribe " + text(mdReqIdAscii, mdReqIdLength) + " " + text(symbolAscii, symbolLength));
        }

        @Override
        public void onInstrumentRefused(final Session s, final byte[] mdReqIdAscii, final int mdReqIdLength,
                final boolean unknownInstrument, final String text) {
            calls.add("refused " + text(mdReqIdAscii, mdReqIdLength) + " unknown=" + unknownInstrument + " " + text);
        }

        @Override
        public void onReplayRequest(final Session s, final byte[] symbolAscii, final int symbolLength,
                final byte[] mdReqIdAscii, final int mdReqIdLength, final long fromSeq, final long toSeq) {
            calls.add("replay " + text(mdReqIdAscii, mdReqIdLength));
        }

        @Override
        public void onSessionDisconnect(final Session s) {
        }

        private static String text(final byte[] bytes, final int length) {
            return new String(bytes, 0, length, StandardCharsets.US_ASCII);
        }
    }
}
