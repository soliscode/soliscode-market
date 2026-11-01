package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.EnumSet;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.fixmd.MarketDataProfile;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.marketdata.fixmd.MdRequestedEntryTypes;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/// T-0121 — unit tests for [MdArtioRequestAdapter] covering admission
/// gates (incremental-disabled, unknown-symbol, session-cap,
/// symbols-per-request, dialect-binding), and the
/// subscribe / unsubscribe / disconnect → bridge delegation.
final class MdArtioRequestAdapterTest {

    private static final byte SOH = 0x01;

    private MdFixAcceptorBridge bridge;
    private DepthCacheStore depthCacheStore;
    private Session session;

    @BeforeEach
    void setUp() {
        bridge = mock(MdFixAcceptorBridge.class);
        depthCacheStore = new DepthCacheStore(2);
        depthCacheStore.register(0,
                new DepthCacheEntry(10, "AAPL", EnumSet.of(FieldGroup.DEPTH)));
        depthCacheStore.register(1,
                new DepthCacheEntry(10, "MSFT", EnumSet.of(FieldGroup.DEPTH)));

        session = mock(Session.class);
        when(session.id()).thenReturn(42L);
        when(session.isActive()).thenReturn(true);
        when(session.lastSentMsgSeqNum()).thenReturn(7);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong()))
                .thenReturn(1024L);
        final CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn("CLIENT-A");
        when(session.compositeKey()).thenReturn(key);
    }

    @Test
    void successfulSubscribeDelegatesToBridgeWithoutReject() {
        when(bridge.onSubscribeArtio(eq(session), eq(0), any(byte[].class), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        final boolean ok = adapter.onSubscribe(session,
                ascii("AAPL"), 4, ascii("REQ-1"), 5, false, 1);

        assertThat(ok).isTrue();
        verify(bridge).onSubscribeArtio(eq(session), eq(0), any(byte[].class), anyBoolean(), anyInt());
        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
        assertThat(adapter.activeSubscriptionCount()).isEqualTo(1);
    }

    @Test
    void aSymbolWithAnIdAbove999_resolves() {
        // T-0341: the lookup used to scan ids 0 to 999 only.
        depthCacheStore.register(3_434, new DepthCacheEntry(10, "ZVZZT", EnumSet.of(FieldGroup.DEPTH)));
        when(bridge.onSubscribeArtio(eq(session), eq(3_434), any(byte[].class), anyBoolean(), anyInt()))
                .thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        assertThat(adapter.onSubscribe(session, ascii("ZVZZT"), 5, ascii("REQ-HI"), 6, false, 1)).isTrue();

        verify(bridge).onSubscribeArtio(eq(session), eq(3_434), any(byte[].class), anyBoolean(), anyInt());
    }

    @Test
    void incrementalDisabledRejects() {
        final MdArtioRequestAdapter adapter = newAdapter(false, null, null);

        final boolean ok = adapter.onSubscribe(session,
                ascii("AAPL"), 4, ascii("REQ-2"), 5, /*incremental=*/ true, 1);

        assertThat(ok).isFalse();
        verify(bridge, never()).onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt());
        final String wire = captureRejectWire();
        assertThat(wire).as("incremental feed off: unsupported MDUpdateType")
                .contains("35=Y").contains("262=REQ-2").contains("|281=6|");
    }

    @Test
    void unknownSymbolRejects() {
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        final boolean ok = adapter.onSubscribe(session,
                ascii("UNKN"), 4, ascii("REQ-3"), 5, false, 1);

        assertThat(ok).isFalse();
        verify(bridge, never()).onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt());
        final String wire = captureRejectWire();
        assertThat(wire).contains("35=Y").contains("262=REQ-3").contains("281=0");
    }

    /// T-0259 — the venue-wide limit counts every session's subscriptions; a request that would
    /// pass it is refused with a 35=Y, as one past the session's limit is.
    @Test
    void theVenueLimit_countsEverySessionsSubscriptions() {
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);
        adapter.setMaxSubscriptions(1);
        final Session other = mock(Session.class);
        when(other.id()).thenReturn(43L);
        when(other.isActive()).thenReturn(true);

        assertThat(adapter.onSubscribe(other, ascii("AAPL"), 4, ascii("REQ-0"), 5, false, 1)).isTrue();
        final boolean second = adapter.onSubscribe(session, ascii("MSFT"), 4, ascii("REQ-1"), 5, false, 1);

        assertThat(second).isFalse();
        assertThat(adapter.subscriptionCount()).isEqualTo(1);
        assertThat(captureRejectWire()).contains("35=Y").contains("262=REQ-1").contains("|281=2|")
                .contains("58=Venue subscription limit exceeded");
    }

    @Test
    void sessionLimitRejectsAfterCapReached() {
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, /*maxPerSession=*/ 1, null);

        assertThat(adapter.onSubscribe(session,
                ascii("AAPL"), 4, ascii("REQ-1"), 5, false, 1)).isTrue();
        // Second distinct symbol triggers the cap.
        final boolean second = adapter.onSubscribe(session,
                ascii("MSFT"), 4, ascii("REQ-2"), 5, false, 1);

        assertThat(second).isFalse();
        verify(bridge, times(1)).onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt());
        final String wire = captureRejectWire();
        assertThat(wire).as("subscription limit: insufficient bandwidth, the closest FIX 4.4 value")
                .contains("35=Y").contains("262=REQ-2").contains("|281=2|");
    }

    @Test
    void updateTypeTheVenueDoesNotOffer_isRejectedWithReason6() {
        when(bridge.profile()).thenReturn(profile(MarketDataProfile.DeliveryModel.SNAPSHOT_ONLY));
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        final boolean ok = adapter.onSubscribe(session,
                ascii("AAPL"), 4, ascii("REQ-6"), 5, /*incremental=*/ true, 1, MdRequestedEntryTypes.BOOK);

        assertThat(ok).isFalse();
        verify(bridge, never()).onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt());
        assertThat(captureRejectWire()).contains("35=Y").contains("262=REQ-6").contains("281=6");
    }

    @Test
    void fullRefreshOnAnIncrementalOnlyVenue_isRejectedWithReason6() {
        when(bridge.profile()).thenReturn(profile(MarketDataProfile.DeliveryModel.INCREMENTAL_ONLY));
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        final boolean ok = adapter.onSubscribe(session,
                ascii("AAPL"), 4, ascii("REQ-7"), 5, /*incremental=*/ false, 1, MdRequestedEntryTypes.BOOK);

        assertThat(ok).isFalse();
        assertThat(captureRejectWire()).contains("35=Y").contains("281=6");
    }

    @Test
    void updateTypeMismatch_isAcceptedWhenTheVenueModelWins() {
        when(bridge.profile()).thenReturn(profile(MarketDataProfile.DeliveryModel.SNAPSHOT_ONLY)
                .withUpdateTypeMismatch(MarketDataProfile.UpdateTypeMismatch.VENUE_MODEL_WINS));
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        assertThat(adapter.onSubscribe(session,
                ascii("AAPL"), 4, ascii("REQ-8"), 5, /*incremental=*/ true, 1, MdRequestedEntryTypes.BOOK)).isTrue();
        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
    }

    @Test
    void entryTypeTheVenueDoesNotPublish_isRejectedWithReason8() {
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        final boolean ok = adapter.onSubscribe(session, ascii("AAPL"), 4, ascii("REQ-9"), 5, false, 1,
                MdRequestedEntryTypes.BOOK | MdRequestedEntryTypes.UNSUPPORTED);

        assertThat(ok).isFalse();
        verify(bridge, never()).onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt());
        assertThat(captureRejectWire()).contains("35=Y").contains("262=REQ-9").contains("281=8");
    }

    @Test
    void requestWithNoEntryTypes_isRejectedWithReason8() {
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        assertThat(adapter.onSubscribe(session, ascii("AAPL"), 4, ascii("REQ-A"), 5, false, 1, 0)).isFalse();
        assertThat(captureRejectWire()).contains("281=8");
    }

    @Test
    void entryTypesAreNotChecked_whenTheVenueIgnoresTheRequestList() {
        when(bridge.profile()).thenReturn(MarketDataProfile.defaults()
                .withEntryTypePolicy(MarketDataProfile.EntryTypePolicy.IGNORE_REQUEST));
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        assertThat(adapter.onSubscribe(session, ascii("AAPL"), 4, ascii("REQ-B"), 5, false, 1,
                MdRequestedEntryTypes.UNSUPPORTED)).isTrue();
    }

    @Test
    void tradesOnlyRequest_isPassedToTheBridgeWithItsEntryTypes() {
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        assertThat(adapter.onSubscribe(session, ascii("AAPL"), 4, ascii("REQ-C"), 5, true, 1,
                MdRequestedEntryTypes.TRADE)).isTrue();
        verify(bridge).onSubscribeArtio(eq(session), eq(0), any(byte[].class), eq(true),
                eq(MdRequestedEntryTypes.TRADE));
    }

    private static MarketDataProfile profile(final MarketDataProfile.DeliveryModel model) {
        final MarketDataProfile d = MarketDataProfile.defaults();
        return new MarketDataProfile(model, d.refreshIntervalNanos(), 0L, 0L, 0, d.subscribeConsistency(),
                d.recoveryMode(), 0, d.replayRequestCarrier());
    }

    @Test
    void symbolsPerRequestRejects() {
        final MdArtioRequestAdapter adapter = newAdapter(true, null, /*maxSymbols=*/ 5);

        final boolean ok = adapter.onSubscribe(session,
                ascii("AAPL"), 4, ascii("REQ-4"), 5, false, /*noRelatedSym=*/ 6);

        assertThat(ok).isFalse();
        verify(bridge, never()).onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt());
        final String wire = captureRejectWire();
        assertThat(wire).as("too many symbols: insufficient bandwidth").contains("35=Y").contains("|281=2|");
    }

    @Test
    void dialectBindingFailureRejects() {
        when(bridge.onSubscribeArtio(eq(session), eq(0), any(), anyBoolean(), anyInt())).thenReturn(false);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        final boolean ok = adapter.onSubscribe(session,
                ascii("AAPL"), 4, ascii("REQ-5"), 5, false, 1);

        assertThat(ok).isFalse();
        final String wire = captureRejectWire();
        assertThat(wire).as("no FIX 4.4 reason fits a missing dialect binding: 281 is left out")
                .contains("35=Y").contains("262=REQ-5").doesNotContain("|281=")
                .contains("58=Dialect binding not resolved");
    }

    @Test
    void unsubscribeDelegatesToBridge() {
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);
        adapter.onSubscribe(session, ascii("AAPL"), 4, ascii("REQ-1"), 5, false, 1);

        adapter.onUnsubscribe(session, ascii("AAPL"), 4, ascii("REQ-1"), 5);

        verify(bridge).onUnsubscribeArtio(session, 0);
        assertThat(adapter.activeSubscriptionCount()).isZero();
    }

    @Test
    void sessionDisconnectDelegatesAndClearsCounter() {
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);
        adapter.onSubscribe(session, ascii("AAPL"), 4, ascii("REQ-1"), 5, false, 1);

        adapter.onSessionDisconnect(session);

        verify(bridge).onSessionDisconnectArtio(session);
        assertThat(adapter.activeSubscriptionCount()).isZero();
    }

    @Test
    void unsubscribeForUnknownSymbolIsNoop() {
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);
        adapter.onUnsubscribe(session, ascii("AAPL"), 4, ascii("REQ-1"), 5);
        verify(bridge, never()).onUnsubscribeArtio(any(), anyInt());
        verifyNoMoreInteractions(bridge);
    }

    // ---- T-0231: a request naming several symbols is served for all of them, or rejected whole

    @Test
    void aRequestNamingSeveralSymbols_subscribesEachOfThem() {
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        final boolean ok = adapter.onSubscribeAll(session, new String[] {"AAPL", "MSFT"},
                ascii("REQ-1"), 5, false, 2, MdRequestedEntryTypes.BOOK);

        assertThat(ok).isTrue();
        verify(bridge).onSubscribeArtio(eq(session), eq(0), any(byte[].class), anyBoolean(), anyInt());
        verify(bridge).onSubscribeArtio(eq(session), eq(1), any(byte[].class), anyBoolean(), anyInt());
        verify(session, never()).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
        assertThat(adapter.activeSubscriptionCount()).isEqualTo(2);
    }

    @Test
    void oneUnknownSymbol_rejectsTheWholeRequest_andSubscribesNone() {
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        final boolean ok = adapter.onSubscribeAll(session, new String[] {"AAPL", "UNKN", "MSFT"},
                ascii("REQ-2"), 5, false, 3, MdRequestedEntryTypes.BOOK);

        assertThat(ok).isFalse();
        verify(bridge, never()).onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt());
        assertThat(captureRejectWire()).as("one reject, naming the symbol")
                .contains("35=Y").contains("262=REQ-2").contains("|281=0|").contains("Unknown symbol: UNKN");
        assertThat(adapter.activeSubscriptionCount()).isZero();
    }

    @Test
    void theSessionLimit_countsEverySymbolTheRequestAdds() {
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, /*maxPerSession=*/ 1, null);

        final boolean ok = adapter.onSubscribeAll(session, new String[] {"AAPL", "MSFT"},
                ascii("REQ-3"), 5, false, 2, MdRequestedEntryTypes.BOOK);

        assertThat(ok).isFalse();
        verify(bridge, never()).onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt());
        assertThat(captureRejectWire()).contains("262=REQ-3").contains("|281=2|");
        assertThat(adapter.activeSubscriptionCount()).isZero();
    }

    @Test
    void theSymbolsPerRequestLimit_countsTheSymbolsNamed_whateverNoRelatedSymSays() {
        final MdArtioRequestAdapter adapter = newAdapter(true, null, /*maxSymbols=*/ 1);

        final boolean ok = adapter.onSubscribeAll(session, new String[] {"AAPL", "MSFT"},
                ascii("REQ-4"), 5, false, /*noRelatedSym=*/ 1, MdRequestedEntryTypes.BOOK);

        assertThat(ok).isFalse();
        verify(bridge, never()).onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt());
        assertThat(captureRejectWire()).contains("262=REQ-4").contains("|281=2|");
    }

    @Test
    void aSymbolNamedTwice_isSubscribedOnce() {
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, /*maxPerSession=*/ 2, null);

        final boolean ok = adapter.onSubscribeAll(session, new String[] {"AAPL", "AAPL", "MSFT"},
                ascii("REQ-5"), 5, false, 3, MdRequestedEntryTypes.BOOK);

        assertThat(ok).isTrue();
        verify(bridge, times(1)).onSubscribeArtio(eq(session), eq(0), any(byte[].class), anyBoolean(), anyInt());
        assertThat(adapter.activeSubscriptionCount()).isEqualTo(2);
    }

    @Test
    void aBridgeRefusalPartWay_undoesTheSymbolsAlreadySubscribedByTheRequest() {
        when(bridge.onSubscribeArtio(eq(session), eq(0), any(byte[].class), anyBoolean(), anyInt())).thenReturn(true);
        when(bridge.onSubscribeArtio(eq(session), eq(1), any(byte[].class), anyBoolean(), anyInt())).thenReturn(false);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        final boolean ok = adapter.onSubscribeAll(session, new String[] {"AAPL", "MSFT"},
                ascii("REQ-6"), 5, false, 2, MdRequestedEntryTypes.BOOK);

        assertThat(ok).isFalse();
        verify(bridge).onUnsubscribeArtio(session, 0);
        assertThat(adapter.activeSubscriptionCount()).isZero();
        assertThat(captureRejectWire()).contains("35=Y").contains("262=REQ-6");
    }

    @Test
    void anUnsubscribeNamingSeveralSymbols_removesEachOfThem() {
        when(bridge.onSubscribeArtio(any(), anyInt(), any(), anyBoolean(), anyInt())).thenReturn(true);
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);
        adapter.onSubscribeAll(session, new String[] {"AAPL", "MSFT"},
                ascii("REQ-7"), 5, false, 2, MdRequestedEntryTypes.BOOK);

        adapter.onUnsubscribeAll(session, new String[] {"AAPL", "MSFT"}, ascii("REQ-7"), 5);

        verify(bridge).onUnsubscribeArtio(session, 0);
        verify(bridge).onUnsubscribeArtio(session, 1);
        assertThat(adapter.activeSubscriptionCount()).isZero();
    }

    @Test
    void anUnservableRequest_isAnsweredWithAReject() {
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        adapter.onUnservableRequest(session, ascii("REQ-8"), 5, true, "Too many symbols in request");

        assertThat(captureRejectWire()).contains("35=Y").contains("262=REQ-8").contains("|281=2|")
                .contains("Too many symbols in request");
    }

    /// Feature 041 RD-4: an unknown or mismatched SecurityID is refused as an unknown symbol.
    @Test
    void anUnknownInstrumentBySecurityId_isRejectedWithTheUnknownSymbolReason() {
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        adapter.onInstrumentRefused(session, ascii("REQ-9"), 5, true,
                "Unknown SecurityID 912828XG0 (SecurityIDSource 1)");

        assertThat(captureRejectWire()).contains("35=Y").contains("262=REQ-9").contains("|281=0|")
                .contains("58=Unknown SecurityID 912828XG0 (SecurityIDSource 1)|");
    }

    /// Feature 041 RD-4: half a SecurityID pair is refused with no MDReqRejReason.
    @Test
    void halfASecurityIdPair_isRejectedWithNoReason() {
        final MdArtioRequestAdapter adapter = newAdapter(true, null, null);

        adapter.onInstrumentRefused(session, ascii("REQ-A"), 5, false, "SecurityID requires SecurityIDSource");

        assertThat(captureRejectWire()).contains("35=Y").contains("262=REQ-A").doesNotContain("281=")
                .contains("58=SecurityID requires SecurityIDSource|");
    }

    private MdArtioRequestAdapter newAdapter(final boolean incremental,
                                              final Integer maxSubsPerSession,
                                              final Integer maxSymbolsPerRequest) {
        return new MdArtioRequestAdapter(bridge, depthCacheStore,
                incremental, maxSubsPerSession, maxSymbolsPerRequest);
    }

    private String captureRejectWire() {
        final ArgumentCaptor<DirectBuffer> bufCap = ArgumentCaptor.forClass(DirectBuffer.class);
        final ArgumentCaptor<Integer> offCap = ArgumentCaptor.forClass(Integer.class);
        final ArgumentCaptor<Integer> lenCap = ArgumentCaptor.forClass(Integer.class);
        verify(session).trySend(bufCap.capture(), offCap.capture(), lenCap.capture(),
                anyInt(), anyLong());
        final byte[] bytes = new byte[lenCap.getValue()];
        bufCap.getValue().getBytes(offCap.getValue(), bytes);
        return new String(bytes, StandardCharsets.US_ASCII).replace((char) SOH, '|');
    }

    private static byte[] ascii(final String s) {
        final byte[] src = s.getBytes(StandardCharsets.US_ASCII);
        // Mimic the OTF acceptor's pre-sized buffer with trailing zeros.
        final byte[] padded = new byte[64];
        System.arraycopy(src, 0, padded, 0, src.length);
        return padded;
    }
}
