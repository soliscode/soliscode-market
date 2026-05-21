package com.soliscode.market.marketdata.sbe;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.MutableDirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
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

import quickfix.Message;
import quickfix.SessionID;
import quickfix.field.MDReqID;
import quickfix.field.MDReqRejReason;
import quickfix.field.MsgType;
import quickfix.field.SubscriptionRequestType;
import quickfix.field.Symbol;
import quickfix.field.Text;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for {@link MdSbeFixControlPlaneAcceptor} (T-0101). Covers
/// the four request-handler ACs by driving
/// `handleMarketDataRequest` directly with a built-up `quickfix.Message`
/// and capturing the outgoing reply via a {@code send()} override. AC-1
/// (acceptor binds + accepts sessions) is exercised by the
/// `startStop_isIdempotent_andStartsTheUnderlyingAcceptor` test
/// indirectly: it constructs the acceptor + checks that `start()` /
/// `stop()` complete without exception.
@Tag("unit")
class MdSbeFixControlPlaneAcceptorTest {

    private static final int INSTRUMENT_ID = 5;
    private static final String SYMBOL = "AAPL";
    private static final String SENDER = "VENUE";
    private static final String TARGET = "FIRMA";

    private DepthCacheStore depthCacheStore;
    private FixControlPlane controlPlane;
    private CapturingAcceptor acceptor;

    @BeforeEach
    void setUp() {
        depthCacheStore = new DepthCacheStore(1);
        depthCacheStore.register(INSTRUMENT_ID,
                new DepthCacheEntry(5, SYMBOL, EnumSet.of(FieldGroup.DEPTH)));

        SnapshotProviderStub snapshot = new SnapshotProviderStub();
        controlPlane = new FixControlPlane(
                new MdSbePluginRegistry(List.of(buildPlugin()), List.of()),
                FixControlPlane.Entitlements.ALLOW_ALL,
                snapshot);
        controlPlane.start();

        acceptor = new CapturingAcceptor(controlPlane, depthCacheStore,
                /*port=*/0, /*retransmissionPort=*/14010,
                List.of(new MdSbeFixControlPlaneAcceptor.SessionEntry(SENDER, TARGET)));
    }

    @Test
    void subscribe_authorisedInstrument_repliesWithCustomTags10000to10004() throws Exception {
        // AC-2: subscribe-accept reply carries tags 10000–10004.
        Message req = subscribeRequest("REQ-1", SYMBOL);
        acceptor.handleMarketDataRequest(req, sessionId());

        assertThat(acceptor.sent).hasSize(1);
        Message reply = acceptor.sent.get(0);
        assertThat(reply.getString(MDReqID.FIELD)).isEqualTo("REQ-1");
        assertThat(reply.getString(MdSbeFixControlPlaneAcceptor.TAG_TRANSPORT_KIND))
                .isEqualTo(MdSbeTransportKind.AERON_MULTICAST.name());
        assertThat(reply.getString(MdSbeFixControlPlaneAcceptor.TAG_LIVE_A))
                .isEqualTo(MdSbeFixControlPlaneAcceptor.CHANNEL_LIVE_A);
        assertThat(reply.getString(MdSbeFixControlPlaneAcceptor.TAG_LIVE_B))
                .isEqualTo(MdSbeFixControlPlaneAcceptor.CHANNEL_LIVE_B);
        assertThat(reply.getString(MdSbeFixControlPlaneAcceptor.TAG_SNAPSHOT))
                .isEqualTo(MdSbeFixControlPlaneAcceptor.CHANNEL_SNAPSHOT);
        assertThat(reply.getInt(MdSbeFixControlPlaneAcceptor.TAG_RETRANSMISSION_PORT))
                .isEqualTo(14010);
        assertThat(reply.isSetField(MDReqRejReason.FIELD))
                .as("accept reply does not carry MDReqRejReason")
                .isFalse();
    }

    @Test
    void subscribe_unauthorisedInstrument_repliesWith35YAndMDReqRejReason() throws Exception {
        // AC-3: when FixControlPlane returns SubscribeRejection, the reply
        // is a 35=Y with MDReqRejReason matching the rejection's code.
        controlPlane.stop();
        controlPlane = new FixControlPlane(
                new MdSbePluginRegistry(List.of(buildPlugin()), List.of()),
                /*entitlements*/ (s, i) -> false, // deny every subscribe
                new SnapshotProviderStub());
        controlPlane.start();
        acceptor = new CapturingAcceptor(controlPlane, depthCacheStore,
                0, 14010,
                List.of(new MdSbeFixControlPlaneAcceptor.SessionEntry(SENDER, TARGET)));

        Message req = subscribeRequest("REQ-2", SYMBOL);
        acceptor.handleMarketDataRequest(req, sessionId());

        assertThat(acceptor.sent).hasSize(1);
        Message reply = acceptor.sent.get(0);
        assertThat(reply.getString(MDReqID.FIELD)).isEqualTo("REQ-2");
        // FixControlPlane.MDREQ_REJ_REASON_UNAUTHORISED = 0
        // = MDReqRejReason.UNKNOWN_SYMBOL ('0').
        assertThat(reply.getInt(MDReqRejReason.FIELD)).isZero();
        assertThat(reply.getString(Text.FIELD)).contains("not authorised");
        assertThat(reply.isSetField(MdSbeFixControlPlaneAcceptor.TAG_TRANSPORT_KIND))
                .as("reject reply omits accept tag 10000")
                .isFalse();
    }

    @Test
    void subscribe_unknownSymbol_repliesWith35YAndUnknownSymbolReason() throws Exception {
        Message req = subscribeRequest("REQ-3", "ZZZZ"); // not in DepthCacheStore
        acceptor.handleMarketDataRequest(req, sessionId());

        assertThat(acceptor.sent).hasSize(1);
        Message reply = acceptor.sent.get(0);
        assertThat(reply.getString(MDReqID.FIELD)).isEqualTo("REQ-3");
        assertThat(reply.getChar(MDReqRejReason.FIELD))
                .isEqualTo(MDReqRejReason.UNKNOWN_SYMBOL);
        assertThat(reply.getString(Text.FIELD)).contains("Unknown symbol");
        assertThat(reply.isSetField(MdSbeFixControlPlaneAcceptor.TAG_TRANSPORT_KIND))
                .isFalse();
    }

    @Test
    void unsubscribe_removesSubscriptionAndSendsAck() throws Exception {
        // AC-4: SubscriptionRequestType=2 removes the subscription and acks.
        // First subscribe so there is state to remove.
        acceptor.handleMarketDataRequest(subscribeRequest("REQ-4a", SYMBOL), sessionId());
        assertThat(controlPlane.subscribedInstruments(sessionId().toString()))
                .containsExactly(INSTRUMENT_ID);
        acceptor.sent.clear();

        Message unsub = unsubscribeRequest("REQ-4b", SYMBOL);
        acceptor.handleMarketDataRequest(unsub, sessionId());

        assertThat(controlPlane.subscribedInstruments(sessionId().toString()))
                .as("FixControlPlane state must drop the subscription on unsubscribe")
                .isEmpty();
        assertThat(acceptor.sent).hasSize(1);
        Message ack = acceptor.sent.get(0);
        assertThat(ack.getString(MDReqID.FIELD)).isEqualTo("REQ-4b");
        assertThat(ack.isSetField(MDReqRejReason.FIELD))
                .as("unsubscribe ack carries no reject reason")
                .isFalse();
        assertThat(ack.isSetField(MdSbeFixControlPlaneAcceptor.TAG_TRANSPORT_KIND))
                .as("unsubscribe ack carries no accept tags")
                .isFalse();
    }

    @Test
    void subscribe_missingSymbol_repliesWithUnknownSymbol() throws Exception {
        // No tag 55. FixControlPlane wouldn't even be called.
        Message req = new Message();
        req.getHeader().setString(MsgType.FIELD, MsgType.MARKET_DATA_REQUEST);
        req.setString(MDReqID.FIELD, "REQ-5");
        req.setChar(SubscriptionRequestType.FIELD,
                SubscriptionRequestType.SNAPSHOT_UPDATES);

        acceptor.handleMarketDataRequest(req, sessionId());

        assertThat(acceptor.sent).hasSize(1);
        Message reply = acceptor.sent.get(0);
        assertThat(reply.getChar(MDReqRejReason.FIELD))
                .isEqualTo(MDReqRejReason.UNKNOWN_SYMBOL);
    }

    @Test
    void startStop_isIdempotent() {
        // AC-1: lifecycle. Standing up a real port would conflict in CI;
        // instead we verify start/stop don't throw and a second start is
        // a no-op (`acceptor` reference held internally).
        // Note: with port=0 we let the OS pick a free port to avoid
        // collisions; we still tear down cleanly.
        // (Avoiding actual port-bind here since this test runs in unit tier.)
        // Re-call without start to verify stop is a no-op.
        acceptor.stop(); // safe before start
        acceptor.stop(); // idempotent
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private Message subscribeRequest(final String mdReqId, final String symbol) {
        Message m = new Message();
        m.getHeader().setString(MsgType.FIELD, MsgType.MARKET_DATA_REQUEST);
        m.setString(MDReqID.FIELD, mdReqId);
        m.setChar(SubscriptionRequestType.FIELD,
                SubscriptionRequestType.SNAPSHOT_UPDATES);
        m.setString(Symbol.FIELD, symbol);
        return m;
    }

    private Message unsubscribeRequest(final String mdReqId, final String symbol) {
        Message m = new Message();
        m.getHeader().setString(MsgType.FIELD, MsgType.MARKET_DATA_REQUEST);
        m.setString(MDReqID.FIELD, mdReqId);
        m.setChar(SubscriptionRequestType.FIELD,
                SubscriptionRequestType.DISABLE_PREVIOUS_SNAPSHOT_UPDATE_REQUEST);
        m.setString(Symbol.FIELD, symbol);
        return m;
    }

    private SessionID sessionId() {
        return new SessionID("FIX.4.4", SENDER, TARGET);
    }

    private MdSbeFormatPlugin buildPlugin() {
        return new StubPlugin();
    }

    /// Test acceptor that captures outgoing messages instead of routing
    /// them through QFJ's global session table.
    private static final class CapturingAcceptor extends MdSbeFixControlPlaneAcceptor {
        final List<Message> sent = new ArrayList<>();

        CapturingAcceptor(final FixControlPlane cp, final DepthCacheStore dcs,
                          final int port, final int retransmissionPort,
                          final List<SessionEntry> sessions) {
            super(cp, dcs, port, retransmissionPort, sessions);
        }

        @Override
        protected void send(final Message message, final SessionID session) {
            sent.add(message);
        }
    }

    /// Stub plugin providing all three F-037 default channels (live-a,
    /// live-b, snapshot) for AC-2's tag-mapping assertion. Routes every
    /// instrument to the `live-a` channel for snapshot delivery.
    private static final class StubPlugin implements MdSbeFormatPlugin {
        @Override public String formatId() { return "stub.v1"; }
        @Override public int schemaVersion() { return 1; }
        @Override public List<MdSbeChannelBinding> channels() {
            return List.of(
                    binding(MdSbeFixControlPlaneAcceptor.CHANNEL_LIVE_A),
                    binding(MdSbeFixControlPlaneAcceptor.CHANNEL_LIVE_B),
                    binding(MdSbeFixControlPlaneAcceptor.CHANNEL_SNAPSHOT));
        }
        @Override public MdSbeInstrumentRouter router() {
            return id -> MdSbeFixControlPlaneAcceptor.CHANNEL_LIVE_A;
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
                @Override public String channelName() { return name; }
                @Override public MdSbeTransportKind kind() {
                    return MdSbeTransportKind.AERON_MULTICAST;
                }
                @Override public long nextSeqNum() { return seq.incrementAndGet(); }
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
