/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeFormatPlugin;
import com.soliscode.market.marketdata.spi.MdSbeInstrumentRouter;
import com.soliscode.market.marketdata.spi.MdSbePluginRegistry;
import com.soliscode.market.marketdata.spi.MdSbeSecurityStateEvent;
import com.soliscode.market.marketdata.spi.MdSbeSnapshotProvider;
import com.soliscode.market.marketdata.spi.MdSbeSystemEvent;
import com.soliscode.market.marketdata.spi.MdSbeTrade;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import io.aeron.Publication;
import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Unit tests for {@link MdSbeArtioFixControlPlaneAcceptor} (T-0122) —
/// port of the legacy {@code MdSbeFixControlPlaneAcceptorTest}. Drives
/// `handleMarketDataRequest` directly with byte[] inputs (mirroring what
/// the Artio OTF parser would produce) and captures the assembled reply
/// body via a `send()` override.
@Tag("unit")
class MdSbeArtioFixControlPlaneAcceptorTest {

    private static final byte SOH = 0x01;
    private static final int INSTRUMENT_ID = 5;
    private static final String SYMBOL = "AAPL";
    private static final String SENDER = "VENUE";
    private static final String TARGET = "FIRMA";
    private static final String SESSION_KEY = "FIX.4.4:" + SENDER + "->" + TARGET;
    private static final int RETRANSMISSION_PORT = 14010;
    /// Feature 041: the CUSIP of [#SYMBOL] in the SecurityID tests.
    private static final String CUSIP = "912828XG0";

    private DepthCacheStore depthCacheStore;
    private FixControlPlane controlPlane;
    private CapturingAcceptor acceptor;
    private Session session;

    @BeforeEach
    void setUp() {
        depthCacheStore = new DepthCacheStore(1);
        depthCacheStore.register(INSTRUMENT_ID,
                new DepthCacheEntry(5, SYMBOL, EnumSet.of(FieldGroup.DEPTH)));

        controlPlane = new FixControlPlane(
                new MdSbePluginRegistry(List.of(new StubPlugin()), List.of()),
                FixControlPlane.Entitlements.ALLOW_ALL,
                new SnapshotProviderStub());
        controlPlane.start();

        acceptor = new CapturingAcceptor(controlPlane, depthCacheStore, RETRANSMISSION_PORT);
        session = newSession();
    }

    @Test
    @DisplayName("subscribe authorised instrument replies with custom tags 10000 to 10004")
    void subscribeAuthorisedInstrumentRepliesWithCustomTags10000to10004() {
        acceptor.handleMarketDataRequest(session,
                ascii(SYMBOL), SYMBOL.length(),
                ascii("REQ-1"), "REQ-1".length(),
                (byte) '1');

        assertThat(acceptor.captured).hasSize(1);
        final Capture reply = acceptor.captured.get(0);
        assertThat(reply.mdReqId()).isEqualTo("REQ-1");
        final Map<Integer, String> fields = reply.fields();
        assertThat(fields).containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_TRANSPORT_KIND,
                MdSbeTransportKind.AERON_MULTICAST.name());
        assertThat(fields).containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_LIVE_A,
                MdSbeArtioFixControlPlaneAcceptor.CHANNEL_LIVE_A);
        assertThat(fields).containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_LIVE_B,
                MdSbeArtioFixControlPlaneAcceptor.CHANNEL_LIVE_B);
        assertThat(fields).containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_SNAPSHOT,
                MdSbeArtioFixControlPlaneAcceptor.CHANNEL_SNAPSHOT);
        assertThat(fields).containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_RETRANSMISSION_PORT,
                Integer.toString(RETRANSMISSION_PORT));
        assertThat(fields)
                .as("accept reply does not carry MDReqRejReason (281)")
                .doesNotContainKey(281);
    }

    @Test
    @DisplayName("subscribe unauthorised instrument replies with 35=Y and MD req rej reason")
    void subscribeUnauthorisedInstrumentRepliesWith35YAndMDReqRejReason() {
        controlPlane.stop();
        controlPlane = new FixControlPlane(
                new MdSbePluginRegistry(List.of(new StubPlugin()), List.of()),
                /*entitlements*/ (s, i) -> false,
                new SnapshotProviderStub());
        controlPlane.start();
        acceptor = new CapturingAcceptor(controlPlane, depthCacheStore, RETRANSMISSION_PORT);

        acceptor.handleMarketDataRequest(session,
                ascii(SYMBOL), SYMBOL.length(),
                ascii("REQ-2"), "REQ-2".length(),
                (byte) '1');

        assertThat(acceptor.captured).hasSize(1);
        final Capture reply = acceptor.captured.get(0);
        assertThat(reply.mdReqId()).isEqualTo("REQ-2");
        // FixControlPlane.MDREQ_REJ_REASON_UNAUTHORISED = 0
        assertThat(reply.fields()).containsEntry(281, "0");
        assertThat(reply.fields().get(58)).contains("not authorised");
        assertThat(reply.fields())
                .as("reject reply omits accept tag 10000")
                .doesNotContainKey(MdSbeArtioFixControlPlaneAcceptor.TAG_TRANSPORT_KIND);
    }

    @Test
    @DisplayName("subscribe instrument with no channel replies with 35=Y and no MD req rej reason")
    void subscribeInstrumentWithNoChannelRepliesWith35YAndNoMDReqRejReason() {
        // T-0217: no FIX 4.4 reason describes "this feed has no channel for the instrument";
        // the reject carries the text and no 281 (it used to carry 281=99).
        controlPlane.stop();
        controlPlane = new FixControlPlane(
                new MdSbePluginRegistry(List.of(), List.of()),
                FixControlPlane.Entitlements.ALLOW_ALL,
                new SnapshotProviderStub());
        controlPlane.start();
        acceptor = new CapturingAcceptor(controlPlane, depthCacheStore, RETRANSMISSION_PORT);

        acceptor.handleMarketDataRequest(session,
                ascii(SYMBOL), SYMBOL.length(), ascii("REQ-7"), "REQ-7".length(), (byte) '1');

        assertThat(acceptor.captured).hasSize(1);
        final Capture reply = acceptor.captured.get(0);
        assertThat(reply.mdReqId()).isEqualTo("REQ-7");
        assertThat(reply.fields()).doesNotContainKey(281);
        assertThat(reply.fields().get(58)).isNotBlank();
        assertThat(reply.fields()).doesNotContainKey(MdSbeArtioFixControlPlaneAcceptor.TAG_TRANSPORT_KIND);
    }

    @Test
    @DisplayName("subscribe unknown symbol replies with 35=Y and unknown symbol reason")
    void subscribeUnknownSymbolRepliesWith35YAndUnknownSymbolReason() {
        acceptor.handleMarketDataRequest(session,
                ascii("ZZZZ"), 4, ascii("REQ-3"), 5, (byte) '1');

        assertThat(acceptor.captured).hasSize(1);
        final Capture reply = acceptor.captured.get(0);
        assertThat(reply.mdReqId()).isEqualTo("REQ-3");
        assertThat(reply.fields()).containsEntry(281, "0");
        assertThat(reply.fields().get(58)).contains("Unknown symbol");
        assertThat(reply.fields())
                .doesNotContainKey(MdSbeArtioFixControlPlaneAcceptor.TAG_TRANSPORT_KIND);
    }

    @Test
    @DisplayName("unsubscribe removes subscription and sends ack")
    void unsubscribeRemovesSubscriptionAndSendsAck() {
        acceptor.handleMarketDataRequest(session,
                ascii(SYMBOL), SYMBOL.length(),
                ascii("REQ-4a"), "REQ-4a".length(),
                (byte) '1');
        assertThat(controlPlane.subscribedInstruments(SESSION_KEY))
                .containsExactly(INSTRUMENT_ID);
        acceptor.captured.clear();

        acceptor.handleMarketDataRequest(session,
                ascii(SYMBOL), SYMBOL.length(),
                ascii("REQ-4b"), "REQ-4b".length(),
                (byte) '2');

        assertThat(controlPlane.subscribedInstruments(SESSION_KEY))
                .as("FixControlPlane state must drop the subscription on unsubscribe")
                .isEmpty();
        assertThat(acceptor.captured).hasSize(1);
        final Capture ack = acceptor.captured.get(0);
        assertThat(ack.mdReqId()).isEqualTo("REQ-4b");
        assertThat(ack.fields())
                .as("unsubscribe ack carries no reject reason")
                .doesNotContainKey(281)
                .as("unsubscribe ack carries no accept tags")
                .doesNotContainKey(MdSbeArtioFixControlPlaneAcceptor.TAG_TRANSPORT_KIND);
    }

    @Test
    @DisplayName("subscribe missing symbol replies with unknown symbol")
    void subscribeMissingSymbolRepliesWithUnknownSymbol() {
        acceptor.handleMarketDataRequest(session,
                ascii(""), 0, ascii("REQ-5"), 5, (byte) '1');

        assertThat(acceptor.captured).hasSize(1);
        final Capture reply = acceptor.captured.get(0);
        assertThat(reply.fields()).containsEntry(281, "0");
        assertThat(reply.fields().get(58)).contains("Symbol");
    }

    @Test
    @DisplayName("unsupported subscription request type replies with reject")
    void unsupportedSubscriptionRequestTypeRepliesWithReject() {
        acceptor.handleMarketDataRequest(session,
                ascii(SYMBOL), SYMBOL.length(),
                ascii("REQ-6"), "REQ-6".length(),
                (byte) '3');

        assertThat(acceptor.captured).hasSize(1);
        final Capture reply = acceptor.captured.get(0);
        assertThat(reply.fields()).containsEntry(281, "4");
    }

    // ------------------------------------------------------------------
    // T-0232: a request naming several symbols
    // ------------------------------------------------------------------

    @Test
    @DisplayName("multi symbol subscribe subscribes each symbol and answers each with its own accept")
    void multiSymbolSubscribeSubscribesEachSymbolAndAnswersEachWithItsOwnAccept() {
        twoInstruments(FixControlPlane.Entitlements.ALLOW_ALL);

        acceptor.handleMultiSymbolRequest(session, new String[] {SYMBOL, "MSFT"},
                ascii("REQ-M1"), "REQ-M1".length(), (byte) '1');

        assertThat(acceptor.captured).hasSize(2);
        assertThat(acceptor.captured).allSatisfy(reply -> {
            assertThat(reply.mdReqId()).isEqualTo("REQ-M1");
            assertThat(reply.fields()).containsKey(MdSbeArtioFixControlPlaneAcceptor.TAG_LIVE_A)
                    .doesNotContainKey(281);
        });
        assertThat(acceptor.captured.get(0).fields()).containsEntry(55, SYMBOL);
        assertThat(acceptor.captured.get(1).fields()).containsEntry(55, "MSFT");
        assertThat(controlPlane.subscribedInstruments(SESSION_KEY)).containsExactlyInAnyOrder(INSTRUMENT_ID, 6);
    }

    @Test
    @DisplayName("single symbol accept carries no symbol tag as before")
    void singleSymbolAcceptCarriesNoSymbolTagAsBefore() {
        acceptor.handleMarketDataRequest(session, ascii(SYMBOL), SYMBOL.length(),
                ascii("REQ-S"), "REQ-S".length(), (byte) '1');

        assertThat(acceptor.captured.get(0).fields()).doesNotContainKey(55);
    }

    @Test
    @DisplayName("multi symbol subscribe with an unknown symbol is rejected whole")
    void multiSymbolSubscribeWithAnUnknownSymbolIsRejectedWhole() {
        twoInstruments(FixControlPlane.Entitlements.ALLOW_ALL);

        acceptor.handleMultiSymbolRequest(session, new String[] {SYMBOL, "ZZZZ", "MSFT"},
                ascii("REQ-M2"), "REQ-M2".length(), (byte) '1');

        assertThat(acceptor.captured).as("one reject").hasSize(1);
        assertThat(acceptor.captured.get(0).fields()).containsEntry(281, "0");
        assertThat(acceptor.captured.get(0).fields().get(58)).contains("ZZZZ");
        assertThat(controlPlane.subscribedInstruments(SESSION_KEY)).isEmpty();
    }

    @Test
    @DisplayName("multi symbol subscribe with one symbol not entitled is rejected whole")
    void multiSymbolSubscribeWithOneSymbolNotEntitledIsRejectedWhole() {
        twoInstruments((sessionId, instrumentId) -> instrumentId == INSTRUMENT_ID);

        acceptor.handleMultiSymbolRequest(session, new String[] {SYMBOL, "MSFT"},
                ascii("REQ-M3"), "REQ-M3".length(), (byte) '1');

        assertThat(acceptor.captured).hasSize(1);
        assertThat(acceptor.captured.get(0).fields().get(58)).contains("not authorised");
        assertThat(controlPlane.subscribedInstruments(SESSION_KEY))
                .as("the entitled symbol is not subscribed either").isEmpty();
    }

    @Test
    @DisplayName("a symbol named twice is subscribed and answered once")
    void aSymbolNamedTwiceIsSubscribedAndAnsweredOnce() {
        twoInstruments(FixControlPlane.Entitlements.ALLOW_ALL);

        acceptor.handleMultiSymbolRequest(session, new String[] {SYMBOL, SYMBOL, "MSFT"},
                ascii("REQ-M4"), "REQ-M4".length(), (byte) '1');

        assertThat(acceptor.captured).hasSize(2);
    }

    @Test
    @DisplayName("multi symbol unsubscribe removes each symbol with one ack")
    void multiSymbolUnsubscribeRemovesEachSymbolWithOneAck() {
        twoInstruments(FixControlPlane.Entitlements.ALLOW_ALL);
        acceptor.handleMultiSymbolRequest(session, new String[] {SYMBOL, "MSFT"},
                ascii("REQ-M5"), "REQ-M5".length(), (byte) '1');
        acceptor.captured.clear();

        acceptor.handleMultiSymbolRequest(session, new String[] {SYMBOL, "MSFT"},
                ascii("REQ-M6"), "REQ-M6".length(), (byte) '2');

        assertThat(acceptor.captured).hasSize(1);
        assertThat(acceptor.captured.get(0).fields()).doesNotContainKey(281);
        assertThat(controlPlane.subscribedInstruments(SESSION_KEY)).isEmpty();
    }

    @Test
    @DisplayName("a request naming more symbols than are read is rejected not truncated")
    void aRequestNamingMoreSymbolsThanAreReadIsRejectedNotTruncated() {
        acceptor.handleMultiSymbolRequest(session, null, ascii("REQ-M7"), "REQ-M7".length(), (byte) '1');

        assertThat(acceptor.captured).hasSize(1);
        assertThat(acceptor.captured.get(0).fields()).containsEntry(281, "2");
        assertThat(acceptor.captured.get(0).fields().get(58)).contains("Too many symbols");
    }

    @Test
    @DisplayName("the decoder keeps every symbol of a request")
    void theDecoderKeepsEverySymbolOfARequest() {
        twoInstruments(FixControlPlane.Entitlements.ALLOW_ALL);
        final char soh = (char) SOH;
        final String body = "35=V" + soh + "34=2" + soh + "49=FIRMA" + soh + "56=VENUE" + soh
                + "52=20260105-12:00:00.000" + soh + "262=REQ-W" + soh + "263=1" + soh + "264=0" + soh
                + "146=2" + soh + "55=" + SYMBOL + soh + "55=MSFT" + soh;
        final String unchecked = "8=FIX.4.4" + soh + "9=" + body.length() + soh + body;
        int sum = 0;
        for (final byte b : unchecked.getBytes(StandardCharsets.US_ASCII)) {
            sum += b & 0xFF;
        }
        final byte[] frame = (unchecked + "10=" + String.format("%03d", sum & 0xFF) + soh)
                .getBytes(StandardCharsets.US_ASCII);

        acceptor.onMessage(new org.agrona.concurrent.UnsafeBuffer(frame), 0, frame.length, 1, session, 0,
                'V', 0L, 0L, mock(uk.co.real_logic.artio.library.OnMessageInfo.class));

        assertThat(acceptor.captured).hasSize(2);
        assertThat(acceptor.captured.get(0).fields()).containsEntry(55, SYMBOL);
        assertThat(acceptor.captured.get(1).fields()).containsEntry(55, "MSFT");
    }

    /// T-0232: the venue's own plugin has one channel named `live` whose endpoints are the A
    /// feed and the B feed, and one named `snapshot`. The reply carries each endpoint under its
    /// tag. (The acceptor used to look only for channels named `live-a` / `live-b`, which the
    /// venue's plugin does not have, so a started venue's reply named no channel.)
    @Test
    @DisplayName("accept carries the endpoints of the venues live and snapshot channels")
    void acceptCarriesTheEndpointsOfTheVenuesLiveAndSnapshotChannels() {
        controlPlane.stop();
        controlPlane = new FixControlPlane(
                new MdSbePluginRegistry(List.of(new VenueShapedPlugin()), List.of()),
                FixControlPlane.Entitlements.ALLOW_ALL, new SnapshotProviderStub());
        controlPlane.start();
        acceptor = new CapturingAcceptor(controlPlane, depthCacheStore, RETRANSMISSION_PORT);

        acceptor.handleMarketDataRequest(session, ascii(SYMBOL), SYMBOL.length(),
                ascii("REQ-E"), "REQ-E".length(), (byte) '1');

        final Map<Integer, String> fields = acceptor.captured.get(0).fields();
        assertThat(fields).containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_TRANSPORT_KIND, "AERON_IPC")
                .containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_LIVE_A, "aeron:ipc;stream=1")
                .containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_LIVE_B, "aeron:ipc;stream=2")
                .containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_SNAPSHOT, "aeron:ipc;stream=3");
    }

    /// A plugin shaped like the venue's own: a `live` channel with A and B endpoints, and a
    /// `snapshot` channel.
    private static final class VenueShapedPlugin implements MdSbeFormatPlugin {
        @Override public String formatId() {
            return "venue.v1";
        }

        @Override public int schemaVersion() {
            return 1;
        }

        @Override public List<MdSbeChannelBinding> channels() {
            return List.of(channel("live", List.of("aeron:ipc;stream=1", "aeron:ipc;stream=2")),
                    channel("snapshot", List.of("aeron:ipc;stream=3")));
        }

        @Override public MdSbeInstrumentRouter router() {
            return id -> "live";
        }

        @Override public void start() { /* no-op */ }

        @Override public void stop() { /* no-op */ }

        @Override public void onBookChanged(final BookChanged e) { /* no-op */ }

        @Override public void onBookDelta(final BookDelta e) { /* no-op */ }

        @Override public void onTrade(final MdSbeTrade t) { /* no-op */ }

        @Override public void onSecurityState(final MdSbeSecurityStateEvent e) { /* no-op */ }

        @Override public void onSystemEvent(final MdSbeSystemEvent e) { /* no-op */ }

        private static MdSbeChannelBinding channel(final String name, final List<String> endpoints) {
            return new MdSbeChannelBinding() {
                @Override public String channelName() {
                    return name;
                }

                @Override public MdSbeTransportKind kind() {
                    return MdSbeTransportKind.AERON_IPC;
                }

                @Override public long nextSeqNum() {
                    return 1L;
                }

                @Override public void publish(final MutableDirectBuffer buffer, final int offset, final int length) {
                }

                @Override public List<String> endpoints() {
                    return endpoints;
                }
            };
        }
    }

    /// A plugin whose one channel is neither `live*` nor `snapshot`.
    private static final class OtherChannelPlugin implements MdSbeFormatPlugin {
        @Override public String formatId() {
            return "other.v1";
        }

        @Override public int schemaVersion() {
            return 1;
        }

        @Override public List<MdSbeChannelBinding> channels() {
            return List.of(VenueShapedPlugin.channel("other", List.of()));
        }

        @Override public MdSbeInstrumentRouter router() {
            return id -> "other";
        }

        @Override public void start() { /* no-op */ }

        @Override public void stop() { /* no-op */ }

        @Override public void onBookChanged(final BookChanged e) { /* no-op */ }

        @Override public void onBookDelta(final BookDelta e) { /* no-op */ }

        @Override public void onTrade(final MdSbeTrade t) { /* no-op */ }

        @Override public void onSecurityState(final MdSbeSecurityStateEvent e) { /* no-op */ }

        @Override public void onSystemEvent(final MdSbeSystemEvent e) { /* no-op */ }
    }

    @Test
    @DisplayName("an accept names only the channels the instrument has and no port when none is set")
    void anAcceptNamesOnlyTheChannelsTheInstrumentHasAndNoPortWhenNoneIsSet() {
        controlPlane.stop();
        controlPlane = new FixControlPlane(
                new MdSbePluginRegistry(List.of(new OtherChannelPlugin()), List.of()),
                FixControlPlane.Entitlements.ALLOW_ALL, new SnapshotProviderStub());
        controlPlane.start();
        acceptor = new CapturingAcceptor(controlPlane, depthCacheStore, /*retransmissionPort=*/ 0);

        acceptor.handleMarketDataRequest(session, ascii(SYMBOL), SYMBOL.length(),
                ascii("REQ-O"), "REQ-O".length(), (byte) '1');

        assertThat(acceptor.captured).hasSize(1);
        final Map<Integer, String> fields = acceptor.captured.get(0).fields();
        assertThat(fields).containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_TRANSPORT_KIND, "AERON_IPC")
                .doesNotContainKeys(MdSbeArtioFixControlPlaneAcceptor.TAG_LIVE_A,
                        MdSbeArtioFixControlPlaneAcceptor.TAG_LIVE_B,
                        MdSbeArtioFixControlPlaneAcceptor.TAG_SNAPSHOT,
                        MdSbeArtioFixControlPlaneAcceptor.TAG_RETRANSMISSION_PORT, 281);
    }

    @Test
    @DisplayName("a message other than a market data request is passed over")
    void aMessageOtherThanAMarketDataRequestIsPassedOver() {
        final byte[] frame = fixFrame("35=0|34=2|49=FIRMA|56=VENUE|52=20260105-12:00:00.000|");

        final Action action = acceptor.onMessage(new UnsafeBuffer(frame), 0, frame.length, 1, session, 0,
                '0', 0L, 0L, mock(OnMessageInfo.class));

        assertThat(action).isEqualTo(Action.CONTINUE);
        assertThat(acceptor.captured).isEmpty();
    }

    @Test
    @DisplayName("a request on the wire naming one symbol is served for it")
    void aRequestOnTheWireNamingOneSymbolIsServedForIt() {
        final byte[] frame = fixFrame(requestFields("REQ-1W", 1) + "55=" + SYMBOL + "|");

        final Action action = acceptor.onMessage(new UnsafeBuffer(frame), 0, frame.length, 1, session, 0,
                'V', 0L, 0L, mock(OnMessageInfo.class));

        assertThat(action).isEqualTo(Action.CONTINUE);
        assertThat(acceptor.captured).hasSize(1);
        assertThat(acceptor.captured.get(0).mdReqId()).isEqualTo("REQ-1W");
        assertThat(acceptor.captured.get(0).fields())
                .containsEntry(MdSbeArtioFixControlPlaneAcceptor.TAG_TRANSPORT_KIND,
                        MdSbeTransportKind.AERON_MULTICAST.name())
                .doesNotContainKey(55);
    }

    @Test
    @DisplayName("a request on the wire naming more symbols than are read is rejected")
    void aRequestOnTheWireNamingMoreSymbolsThanAreReadIsRejected() {
        final int count = 257;
        final StringBuilder symbols = new StringBuilder();
        for (int i = 0; i < count; i++) {
            symbols.append("55=S").append(i).append('|');
        }
        final byte[] frame = fixFrame(requestFields("REQ-MANY", count) + symbols);

        acceptor.onMessage(new UnsafeBuffer(frame), 0, frame.length, 1, session, 0,
                'V', 0L, 0L, mock(OnMessageInfo.class));

        assertThat(acceptor.captured).hasSize(1);
        assertThat(acceptor.captured.get(0).fields()).containsEntry(281, "2");
    }

    @Test
    @DisplayName("a reply that fails to send is logged and the session handler carries on")
    void aReplyThatFailsToSendIsLoggedAndTheSessionHandlerCarriesOn() {
        when(session.isActive()).thenReturn(true);
        // Constructed without a sender: every send throws.
        final MdSbeArtioFixControlPlaneAcceptor unwired =
                new MdSbeArtioFixControlPlaneAcceptor(controlPlane, depthCacheStore, RETRANSMISSION_PORT);
        final byte[] frame = fixFrame(requestFields("REQ-X", 1) + "55=" + SYMBOL + "|");

        final Action action = unwired.onMessage(new UnsafeBuffer(frame), 0, frame.length, 1, session, 0,
                'V', 0L, 0L, mock(OnMessageInfo.class));

        assertThat(action).isEqualTo(Action.CONTINUE);
        assertThat(controlPlane.subscribedInstruments(SESSION_KEY))
                .as("the subscription was made before the reply").containsExactly(INSTRUMENT_ID);
    }

    @Test
    @DisplayName("a reply is framed with the request id and sent as a market data request reject")
    void aReplyIsFramedWithTheRequestIdAndSentAsAMarketDataRequestReject() {
        when(session.isActive()).thenReturn(true);
        final List<String> wires = new ArrayList<>();
        final List<Long> types = new ArrayList<>();
        final MdSbeArtioFixControlPlaneAcceptor real = new MdSbeArtioFixControlPlaneAcceptor(
                controlPlane, depthCacheStore, RETRANSMISSION_PORT, (s, frame, messageType) -> {
                    frame.frame(9);
                    final byte[] bytes = new byte[frame.length()];
                    frame.buffer().getBytes(frame.offset(), bytes);
                    wires.add(new String(bytes, StandardCharsets.US_ASCII).replace((char) SOH, '|'));
                    types.add(messageType);
                    return 64L;
                });

        real.handleMarketDataRequest(session, ascii("NOPE"), "NOPE".length(),
                ascii("REQ-F"), "REQ-F".length(), (byte) '1');

        assertThat(wires).hasSize(1);
        assertThat(wires.get(0)).startsWith("8=FIX.4.4|").contains("|35=Y|").contains("|34=9|")
                .contains("|49=" + SENDER + "|").contains("|56=" + TARGET + "|").contains("|262=REQ-F|")
                .contains("|281=0|");
        assertThat(types).containsExactly((long) 'Y');
    }

    @Test
    @DisplayName("a reply to an inactive session is not sent and a refused send is only logged")
    void aReplyToAnInactiveSessionIsNotSentAndARefusedSendIsOnlyLogged() {
        final AtomicInteger sends = new AtomicInteger();
        final long[] position = {Publication.BACK_PRESSURED};
        final MdSbeArtioFixControlPlaneAcceptor real = new MdSbeArtioFixControlPlaneAcceptor(
                controlPlane, depthCacheStore, RETRANSMISSION_PORT, (s, frame, messageType) -> {
                    sends.incrementAndGet();
                    return position[0];
                });

        when(session.isActive()).thenReturn(false);
        real.handleMarketDataRequest(session, ascii("NOPE"), 4, ascii("REQ-I"), 5, (byte) '1');
        assertThat(sends.get()).as("inactive: not sent").isZero();

        when(session.isActive()).thenReturn(true);
        real.handleMarketDataRequest(session, ascii("NOPE"), 4, ascii("REQ-B"), 5, (byte) '1');
        position[0] = Publication.NOT_CONNECTED;
        real.handleMarketDataRequest(session, ascii("NOPE"), 4, ascii("REQ-N"), 5, (byte) '1');
        assertThat(sends.get()).as("each refusal is a single attempt").isEqualTo(2);
    }

    /// The header and `MarketDataRequest` fields of a request for `symbolCount` symbols, ahead of
    /// its `Symbol (55)` entries.
    private static String requestFields(final String mdReqId, final int symbolCount) {
        return "35=V|34=2|49=FIRMA|56=VENUE|52=20260105-12:00:00.000|262=" + mdReqId
                + "|263=1|264=0|146=" + symbolCount + "|";
    }

    /// A whole FIX 4.4 message (`|` for SOH in `fields`) with its BodyLength and CheckSum.
    private static byte[] fixFrame(final String fields) {
        final char soh = (char) SOH;
        final String body = fields.replace('|', soh);
        final String unchecked = "8=FIX.4.4" + soh + "9=" + body.length() + soh + body;
        int sum = 0;
        for (final byte b : unchecked.getBytes(StandardCharsets.US_ASCII)) {
            sum += b & 0xFF;
        }
        return (unchecked + "10=" + String.format("%03d", sum & 0xFF) + soh).getBytes(StandardCharsets.US_ASCII);
    }

    // ------------------------------------------------------------------
    // Feature 041 RD-4: an instrument named by SecurityID (48) + SecurityIDSource (22)
    // ------------------------------------------------------------------

    /// The acceptor over an instrument service where AAPL has the CUSIP [#CUSIP].
    private CapturingAcceptor securityIdAcceptor() {
        final Instrument aapl = mock(Instrument.class);
        when(aapl.symbol()).thenReturn(SYMBOL);
        when(aapl.id()).thenReturn(INSTRUMENT_ID);
        final InstrumentService instruments = mock(InstrumentService.class);
        when(instruments.findInstrumentBySecurityId(SecurityIdSource.CUSIP, CUSIP)).thenReturn(Optional.of(aapl));
        when(instruments.findInstrumentBySecurityId(SecurityIdSource.CUSIP, "000000000")).thenReturn(Optional.empty());
        return new CapturingAcceptor(controlPlane, depthCacheStore, RETRANSMISSION_PORT, instruments);
    }

    private void sendRequest(final MdSbeArtioFixControlPlaneAcceptor target, final String mdReqId,
                             final String entries) {
        final char soh = (char) SOH;
        final String body = "35=V" + soh + "34=2" + soh + "49=FIRMA" + soh + "56=VENUE" + soh
                + "52=20260105-12:00:00.000" + soh + "262=" + mdReqId + soh + "263=1" + soh + "264=0" + soh
                + "146=1" + soh + entries.replace('|', soh);
        final String unchecked = "8=FIX.4.4" + soh + "9=" + body.length() + soh + body;
        int sum = 0;
        for (final byte b : unchecked.getBytes(StandardCharsets.US_ASCII)) {
            sum += b & 0xFF;
        }
        final byte[] frame = (unchecked + "10=" + String.format("%03d", sum & 0xFF) + soh)
                .getBytes(StandardCharsets.US_ASCII);
        target.onMessage(new org.agrona.concurrent.UnsafeBuffer(frame), 0, frame.length, 1, session, 0,
                'V', 0L, 0L, mock(uk.co.real_logic.artio.library.OnMessageInfo.class));
    }

    @Test
    @DisplayName("security id names the instrument and is served as its symbol")
    void securityIdNamesTheInstrumentAndIsServedAsItsSymbol() {
        final CapturingAcceptor target = securityIdAcceptor();

        sendRequest(target, "REQ-S1", "48=" + CUSIP + "|22=1|");

        assertThat(target.captured).hasSize(1);
        final Map<Integer, String> fields = target.captured.get(0).fields();
        assertThat(fields).doesNotContainKey(281);
        assertThat(fields).containsKey(MdSbeArtioFixControlPlaneAcceptor.TAG_RETRANSMISSION_PORT);
        assertThat(controlPlane.subscribedInstruments(SESSION_KEY)).contains(INSTRUMENT_ID);
    }

    @Test
    @DisplayName("security id with the matching symbol is served")
    void securityIdWithTheMatchingSymbolIsServed() {
        final CapturingAcceptor target = securityIdAcceptor();

        sendRequest(target, "REQ-S2", "55=" + SYMBOL + "|48=" + CUSIP + "|22=1|");

        assertThat(target.captured.get(0).fields()).doesNotContainKey(281);
    }

    @Test
    @DisplayName("unknown security id is rejected as an unknown symbol")
    void unknownSecurityIdIsRejectedAsAnUnknownSymbol() {
        final CapturingAcceptor target = securityIdAcceptor();

        sendRequest(target, "REQ-S3", "48=000000000|22=1|");

        final Map<Integer, String> fields = target.captured.get(0).fields();
        assertThat(fields).containsEntry(281, "0")
                .containsEntry(58, "Unknown SecurityID 000000000 (SecurityIDSource 1)");
    }

    @Test
    @DisplayName("security id naming another instrument than the symbol is rejected")
    void securityIdNamingAnotherInstrumentThanTheSymbolIsRejected() {
        final CapturingAcceptor target = securityIdAcceptor();

        sendRequest(target, "REQ-S4", "55=MSFT|48=" + CUSIP + "|22=1|");

        final Map<Integer, String> fields = target.captured.get(0).fields();
        assertThat(fields).containsEntry(281, "0")
                .containsEntry(58, "SecurityID " + CUSIP + " (SecurityIDSource 1) is not Symbol MSFT");
    }

    @Test
    @DisplayName("security id without its source is rejected")
    void securityIdWithoutItsSourceIsRejected() {
        final CapturingAcceptor target = securityIdAcceptor();

        sendRequest(target, "REQ-S5", "48=" + CUSIP + "|");

        final Map<Integer, String> fields = target.captured.get(0).fields();
        assertThat(fields).doesNotContainKey(281).containsEntry(58, "SecurityID requires SecurityIDSource");
    }

    /// Two instruments (AAPL = 5, MSFT = 6) on a control plane with the given entitlements.
    private void twoInstruments(final FixControlPlane.Entitlements entitlements) {
        depthCacheStore = new DepthCacheStore(8);
        depthCacheStore.register(INSTRUMENT_ID, new DepthCacheEntry(5, SYMBOL, EnumSet.of(FieldGroup.DEPTH)));
        depthCacheStore.register(6, new DepthCacheEntry(5, "MSFT", EnumSet.of(FieldGroup.DEPTH)));
        controlPlane.stop();
        controlPlane = new FixControlPlane(
                new MdSbePluginRegistry(List.of(new StubPlugin()), List.of()), entitlements,
                new SnapshotProviderStub());
        controlPlane.start();
        acceptor = new CapturingAcceptor(controlPlane, depthCacheStore, RETRANSMISSION_PORT);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private Session newSession() {
        final Session s = mock(Session.class);
        when(s.id()).thenReturn(1L);
        final CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn(SENDER);
        when(key.remoteCompId()).thenReturn(TARGET);
        when(s.compositeKey()).thenReturn(key);
        return s;
    }

    private static byte[] ascii(final String s) {
        // Mirror the OTF acceptor's pre-sized buffer with trailing zeros.
        final byte[] padded = new byte[64];
        final byte[] src = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(src, 0, padded, 0, src.length);
        return padded;
    }

    /// Captures the body + mdReqId of a reply assembled inside the
    /// acceptor's bodyBuffer. Bypasses Artio framing + send so the test
    /// is independent of the framer/Session collaborators.
    private static final class CapturingAcceptor extends MdSbeArtioFixControlPlaneAcceptor {
        final List<Capture> captured = new ArrayList<>();

        CapturingAcceptor(final FixControlPlane cp, final DepthCacheStore dcs,
                          final int retransmissionPort) {
            super(cp, dcs, retransmissionPort);
        }

        CapturingAcceptor(final FixControlPlane cp, final DepthCacheStore dcs,
                          final int retransmissionPort, final InstrumentService instruments) {
            super(cp, dcs, retransmissionPort, (s, frame, messageType) -> 0L, instruments);
        }

        @Override
        protected void send(final Session sessionArg, final byte[] mdReqId, final int mdReqIdLen,
                             final int bodyLen) {
            captured.add(Capture.of(bodyBufferSnapshot(bodyLen), mdReqId, mdReqIdLen));
        }

        private byte[] bodyBufferSnapshot(final int bodyLen) {
            // The acceptor's bodyBuffer is private; snapshot it by re-running
            // the body builders is impractical. Use reflection? No — instead
            // use the parser-acceptor pattern: parse the assembled body
            // bytes from the framer's frame call. But since we bypassed
            // framing entirely, we need an alternative.
            //
            // Solution: read the body from the parent's body buffer via a
            // package-private accessor in the parent class.
            return parentBodyBuffer(bodyLen);
        }

        private byte[] parentBodyBuffer(final int bodyLen) {
            // The acceptor exposes the assembled body bytes via the
            // package-private bodyBufferRange(int) helper for testing.
            return bodyBufferRange(bodyLen);
        }
    }

    /// One captured reply (body bytes + the mdReqId that would be spliced
    /// in by the framer).
    private record Capture(byte[] body, String mdReqId, Map<Integer, String> fields) {
        static Capture of(final byte[] body, final byte[] mdReqIdBuf, final int mdReqIdLen) {
            final String mdReqId = new String(mdReqIdBuf, 0, mdReqIdLen, StandardCharsets.US_ASCII);
            return new Capture(body, mdReqId, parseFields(body));
        }

        private static Map<Integer, String> parseFields(final byte[] body) {
            // Body bytes look like: 35=Y<SOH>tag=value<SOH>tag=value<SOH>...
            // Parse into a tag→value map. The 35= field (msg type) is
            // skipped — assertions never check it.
            final Map<Integer, String> result = new HashMap<>();
            int pos = 0;
            while (pos < body.length) {
                final int eq = indexOf(body, pos, body.length, (byte) '=');
                if (eq < 0) {
                    break;
                }
                final int soh = indexOf(body, eq + 1, body.length, SOH);
                if (soh < 0) {
                    break;
                }
                final int tag = parseInt(body, pos, eq);
                final String value = new String(body, eq + 1, soh - eq - 1,
                        StandardCharsets.US_ASCII);
                if (tag != 35) {
                    result.put(tag, value);
                }
                pos = soh + 1;
            }
            return result;
        }

        private static int indexOf(final byte[] src, final int from, final int to, final byte target) {
            for (int i = from; i < to; i++) {
                if (src[i] == target) {
                    return i;
                }
            }
            return -1;
        }

        private static int parseInt(final byte[] src, final int from, final int to) {
            int result = 0;
            for (int i = from; i < to; i++) {
                result = result * 10 + (src[i] - '0');
            }
            return result;
        }
    }

    /// Stub plugin providing all three F-037 default channels.
    private static final class StubPlugin implements MdSbeFormatPlugin {
        @Override public String formatId() {
            return "stub.v1";
        }

        @Override public int schemaVersion() {
            return 1;
        }

        @Override public List<MdSbeChannelBinding> channels() {
            return List.of(
                    binding(MdSbeArtioFixControlPlaneAcceptor.CHANNEL_LIVE_A),
                    binding(MdSbeArtioFixControlPlaneAcceptor.CHANNEL_LIVE_B),
                    binding(MdSbeArtioFixControlPlaneAcceptor.CHANNEL_SNAPSHOT));
        }

        @Override public MdSbeInstrumentRouter router() {
            return id -> MdSbeArtioFixControlPlaneAcceptor.CHANNEL_LIVE_A;
        }

        @Override public void start() { /* no-op */ }

        @Override public void stop() { /* no-op */ }

        @Override public void onBookChanged(final BookChanged e) { /* no-op */ }

        @Override public void onBookDelta(final BookDelta e) { /* no-op */ }

        @Override public void onTrade(final MdSbeTrade t) { /* no-op */ }

        @Override public void onSecurityState(final MdSbeSecurityStateEvent e) { /* no-op */ }

        @Override public void onSystemEvent(final MdSbeSystemEvent e) { /* no-op */ }

        private static MdSbeChannelBinding binding(final String name) {
            return new MdSbeChannelBinding() {
                private final AtomicInteger seq = new AtomicInteger();
                @Override public String channelName() {
                    return name;
                }
                @Override public MdSbeTransportKind kind() {
                    return MdSbeTransportKind.AERON_MULTICAST;
                }
                @Override public long nextSeqNum() {
                    return seq.incrementAndGet();
                }
                @Override public void publish(final MutableDirectBuffer buffer,
                                                final int offset, final int length) {
                    // no-op
                }
            };
        }
    }

    private static final class SnapshotProviderStub implements MdSbeSnapshotProvider {
        @Override
        public BookChanged bookChangedFor(final int instrumentId) {
            return null;
        }
    }
}
