/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.marketdata;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fix.Encoded;
import com.soliscode.market.test.fix.FakeFixVenue;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionConfiguration;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// The Artio market-data client without an engine: a mock session takes what it sends (and
/// answers its barrier test requests), and inbound messages are handed to its `onMessage`.
@Tag("unit")
class ArtioMarketDataTestClientTest {

    private static final Duration WAIT = Duration.ofSeconds(2);
    private static final Duration SHORT = Duration.ofMillis(30);

    private final List<FixView> sent = new CopyOnWriteArrayList<>();
    private ArtioMarketDataTestClient client;
    private Session session;
    private volatile boolean answerBarriers = true;
    private volatile long sendResult = 1L;

    @BeforeEach
    void setUp() {
        client = new ArtioMarketDataTestClient("localhost", 1, "MDCLIENT", "VENUE", 30, "/tmp/aeron-test");
        session = mock(Session.class);
        when(session.trySend(any(Encoder.class))).thenAnswer(invocation -> {
            FixView view = Encoded.view(invocation.getArgument(0));
            sent.add(view);
            if ("1".equals(view.msgType()) && answerBarriers) {
                deliver("35=0|112=" + view.getString(FixTags.TEST_REQ_ID) + "|");
            }
            return sendResult;
        });
        client.setSessionForTest(session);
    }

    @Test
    void subscribeSendsAFullRefreshRequestForBidsAndOffers() {
        String reqId = client.subscribeAndReturnReqId("AAPL");

        FixView request = lastSent("V");
        assertThat(request.getString(8)).isEqualTo("FIX.4.4");
        assertThat(request.getString(FixTags.MD_REQ_ID)).isEqualTo(reqId);
        assertThat(request.getChar(263)).isEqualTo('1');
        assertThat(request.getInt(264)).isEqualTo(5);
        assertThat(request.getInt(265)).isZero();
        assertThat(request.getAll(FixTags.MD_ENTRY_TYPE)).containsExactly("0", "1");
        assertThat(request.getAll(FixTags.SYMBOL)).containsExactly("AAPL");
        assertThat(request.isSetField(1182)).isFalse();
        assertThat(client.subscribeSendNanos(reqId)).isNotNull();
    }

    @Test
    void tradesSeveralSymbolsAndIncrementalsAreRequestedAsAsked() {
        client.requestTrades(true);
        client.subscribeAll("AAPL", "MSFT", "IBM");
        FixView all = lastSent("V");
        assertThat(all.getAll(FixTags.SYMBOL)).containsExactly("AAPL", "MSFT", "IBM");
        assertThat(all.getAll(FixTags.MD_ENTRY_TYPE)).containsExactly("0", "1", "2");

        String reqId = client.subscribeIncrementalAndReturnReqId("AAPL");
        FixView incremental = lastSent("V");
        assertThat(incremental.getString(FixTags.MD_REQ_ID)).isEqualTo(reqId);
        assertThat(incremental.getInt(265)).isEqualTo(1);

        client.requestReplay("AAPL", 5, 9);
        FixView replay = lastSent("V");
        assertThat(replay.getInt(1182)).isEqualTo(5);
        assertThat(replay.getInt(1183)).isEqualTo(9);
        client.requestReplay("AAPL", 9, 5);
        assertThat(lastSent("V").isSetField(1182)).isFalse();
    }

    @Test
    void unsubscribeSendsADisableRequestAndWaitsForTheBarrier() {
        client.unsubscribe("AAPL");

        FixView request = sent.get(0);
        assertThat(request.getChar(263)).isEqualTo('2');
        assertThat(request.isSetField(265)).isFalse();
        assertThat(lastSent("1").getString(FixTags.TEST_REQ_ID)).startsWith("BARRIER-");

        client.unsubscribeAll("AAPL", "MSFT");
        assertThat(lastSent("V").getAll(FixTags.SYMBOL)).containsExactly("AAPL", "MSFT");
    }

    @Test
    void anUnansweredBarrierTimesOut() {
        answerBarriers = false;

        assertThat(client.awaitVenueProcessed(SHORT)).isFalse();
    }

    @Test
    void onAFixt11SessionTheBeginStringIsFixt() {
        client.enableFixt11("9");

        client.subscribe("AAPL");
        assertThat(lastSent("V").getString(8)).isEqualTo("FIXT.1.1");
        client.subscribeBySecurityId("AAPL", "037833100", "1");
        FixView byId = lastSent("V");
        assertThat(byId.getString(8)).isEqualTo("FIXT.1.1");
        assertThat(byId.getString(48)).isEqualTo("037833100");
        assertThat(byId.getString(22)).isEqualTo("1");
        assertThat(client.awaitVenueProcessed(WAIT)).isTrue();
        assertThat(lastSent("1").getString(8)).isEqualTo("FIXT.1.1");
        assertThat(client.sessionId()).isEqualTo("FIXT.1.1:MDCLIENT->VENUE");
    }

    @Test
    void aRefusedSendFails() {
        sendResult = -1L;

        assertThatThrownBy(() -> client.subscribe("AAPL")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("symbols=AAPL");
        assertThatThrownBy(() -> client.awaitVenueProcessed(WAIT)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TestRequestEncoder");
    }

    @Test
    void nothingIsSentBeforeTheClientStarts() {
        ArtioMarketDataTestClient idle = new ArtioMarketDataTestClient("localhost", 1, "IDLE", "VENUE", 30, null);

        assertThatThrownBy(() -> idle.subscribe("AAPL")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not started");
        assertThat(idle.awaitDisconnected(SHORT)).isTrue();
        assertThat(idle.sessionId()).isEqualTo("FIX.4.4:IDLE->VENUE");
        idle.stop();
    }

    @Test
    void snapshotsAreQueuedBySymbolWithTheirFirstArrival() {
        String reqId = client.subscribeAndReturnReqId("AAPL");
        deliver("35=W|262=" + reqId + "|55=AAPL|268=1|269=0|270=10|271=5|");
        deliver("35=W|55=MSFT|268=0|");
        deliver("35=W|268=0|");

        assertThat(client.awaitSnapshot("AAPL", WAIT).getString(FixTags.MD_ENTRY_PX)).isEqualTo("10");
        assertThat(client.firstSnapshotArrivalNanos(reqId)).isNotNull();
        assertThat(client.capturedSnapshots("AAPL")).hasSize(1);
        assertThat(client.capturedSnapshots("MSFT")).hasSize(1);
        assertThat(client.capturedMessages()).hasSize(3);
        assertThatThrownBy(() -> client.awaitSnapshot("AAPL", SHORT)).isInstanceOf(AssertionError.class);
        client.assertNoSnapshotWithin("AAPL", SHORT);

        deliver("35=W|55=AAPL|268=2|269=0|270=10|271=5|269=1|270=11|271=5|");
        assertThat(client.awaitSnapshotWith("AAPL", 1, 1, WAIT).getInt(FixTags.NO_MD_ENTRIES)).isEqualTo(2);
        deliver("35=W|55=AAPL|268=0|");
        assertThatThrownBy(() -> client.assertNoSnapshotWithin("AAPL", WAIT)).isInstanceOf(AssertionError.class);
    }

    @Test
    void incrementalsAreQueuedForTheSymbolOfTheirRequest() {
        String reqId = client.subscribeIncrementalAndReturnReqId("AAPL");
        deliver("35=X|262=" + reqId + "|83=7|268=1|279=0|269=0|270=10|271=5|");
        deliver("35=X|262=UNKNOWN|83=8|268=0|");
        deliver("35=X|83=9|268=0|");
        deliver("35=X|262=" + reqId + "|268=0|");

        assertThat(client.awaitIncremental("AAPL", WAIT).getLong(FixTags.RPT_SEQ)).isEqualTo(7);
        assertThat(client.awaitIncremental("AAPL", WAIT).isSetField(FixTags.RPT_SEQ)).isFalse();
        assertThat(client.incrementalArrivalNanos(7)).isNotNull();
        assertThat(client.incrementalArrivalNanos(9)).isNotNull();
        assertThat(client.incrementalArrivalNanos(reqId, 7)).isNotNull();
        assertThat(client.incrementalArrivalNanos("UNKNOWN", 8)).isNotNull();
        assertThat(client.capturedIncrementalCount("AAPL")).isZero();
        assertThat(client.capturedIncrementalCount("IBM")).isZero();
        client.assertNoIncrementalWithin("AAPL", SHORT);
        assertThatThrownBy(() -> client.awaitIncremental("AAPL", SHORT)).isInstanceOf(AssertionError.class);

        deliver("35=X|262=" + reqId + "|83=10|268=0|");
        assertThatThrownBy(() -> client.assertNoIncrementalWithin("AAPL", WAIT))
                .isInstanceOf(AssertionError.class).hasMessageContaining("symbol=AAPL");

        client.clearLatencyTaps();
        assertThat(client.incrementalArrivalNanos(7)).isNull();
    }

    @Test
    void statusRejectsAndReplayAnswersAreQueuedAndReferenceDataKept() {
        deliver("35=f|55=AAPL|326=17|");
        deliver("35=f|326=17|");
        deliver("35=Y|262=R1|281=0|");
        deliver("35=BX|1346=A1|");
        deliver("35=BY|1356=A1|");
        deliver("35=y|320=L1|");
        deliver("35=d|55=AAPL|");
        deliver("35=j|45=1|");
        deliver("35=0|112=NOBODY|");
        deliver("35=0|");
        deliver("35=3|45=1|");

        assertThat(client.awaitSecurityStatus("AAPL", WAIT).getInt(326)).isEqualTo(17);
        assertThatThrownBy(() -> client.awaitSecurityStatus("AAPL", SHORT)).isInstanceOf(AssertionError.class);
        assertThat(client.awaitMarketDataRequestReject(WAIT).getString(FixTags.MD_REQ_ID)).isEqualTo("R1");
        assertThatThrownBy(() -> client.awaitMarketDataRequestReject(SHORT)).isInstanceOf(AssertionError.class);
        assertThat(client.awaitApplicationMessageAck(WAIT).msgType()).isEqualTo("BX");
        assertThatThrownBy(() -> client.awaitApplicationMessageAck(SHORT)).isInstanceOf(AssertionError.class);
        assertThat(client.awaitApplicationMessageReport(WAIT).msgType()).isEqualTo("BY");
        assertThatThrownBy(() -> client.awaitApplicationMessageReport(SHORT)).isInstanceOf(AssertionError.class);
        assertThat(client.capturedMessages()).extracting(FixView::msgType)
                .containsExactly("f", "f", "Y", "BX", "BY", "y", "d", "j");
    }

    @Test
    void clearCapturedUnsubscribesTheOpenSubscriptionsAndEmptiesTheQueues() {
        client.requestTrades(true);
        client.subscribe("AAPL");
        client.subscribeIncremental("MSFT");
        deliver("35=W|55=AAPL|268=0|");
        deliver("35=Y|262=R1|281=0|");
        sent.clear();

        client.clearCaptured();

        assertThat(sent).extracting(FixView::msgType).containsExactlyInAnyOrder("V", "V", "1");
        assertThat(sent).filteredOn(v -> "V".equals(v.msgType()))
                .allSatisfy(v -> assertThat(v.getChar(263)).isEqualTo('2'));
        assertThat(client.capturedMessages()).isEmpty();
        assertThatThrownBy(() -> client.awaitMarketDataRequestReject(SHORT)).isInstanceOf(AssertionError.class);

        // Nothing open now: nothing sent; and the trade request was reset.
        sent.clear();
        client.clearCaptured();
        assertThat(sent).isEmpty();
        client.subscribe("AAPL");
        assertThat(lastSent("V").getAll(FixTags.MD_ENTRY_TYPE)).containsExactly("0", "1");
    }

    @Test
    void clearCapturedGoesOnWhenAnUnsubscribeFails() {
        client.subscribe("AAPL");
        deliver("35=W|55=AAPL|268=0|");
        sendResult = -1L;
        sent.clear();

        client.drainAndClear(SHORT);

        // The refused unsubscribe was the only send: no barrier follows it.
        assertThat(sent).extracting(FixView::msgType).containsExactly("V");
        assertThat(client.capturedSnapshots("AAPL")).isEmpty();
        sendResult = 1L;
        sent.clear();
        client.clearCaptured();
        assertThat(sent).isEmpty();
    }

    @Test
    void stopLogsOutAndForgetsTheSession() {
        when(session.state()).thenReturn(SessionState.ACTIVE);

        client.stop();

        verify(session).logoutAndDisconnect();
        assertThat(client.awaitDisconnected(SHORT)).isTrue();
        assertThatThrownBy(() -> client.subscribe("AAPL")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void stopGoesOnWhenTheLogoutFails() {
        when(session.logoutAndDisconnect()).thenThrow(new IllegalStateException("gone"));

        client.stop();

        assertThat(client.awaitDisconnected(SHORT)).isTrue();
    }

    @Test
    void awaitDisconnectedReportsTheSessionsState() {
        when(session.state()).thenReturn(SessionState.DISCONNECTED);
        assertThat(client.awaitDisconnected(SHORT)).isTrue();

        when(session.state()).thenReturn(SessionState.ACTIVE);
        assertThat(client.awaitDisconnected(SHORT)).isFalse();
    }

    @Test
    void theLibraryAndSessionAreConfiguredForTheSessionLayerChosen() {
        client.libraryStreamIds(13, 14);
        LibraryConfiguration fix44 = client.libraryConfiguration(Path.of("/tmp/mon"));
        assertThat(fix44.inboundLibraryStream()).isEqualTo(13);
        assertThat(fix44.aeronContext().aeronDirectoryName()).isEqualTo("/tmp/aeron-test");
        SessionConfiguration session44 = client.sessionConfiguration();
        assertThat(session44.senderCompId()).isEqualTo("MDCLIENT");
        assertThat(session44.targetCompId()).isEqualTo("VENUE");

        client.enableFixt11("9");
        LibraryConfiguration fixt = client.libraryConfiguration(Path.of("/tmp/mon"));
        assertThat(fixt.sessionCustomisationStrategy()).isNotSameAs(fix44.sessionCustomisationStrategy());
        assertThat(client.sessionConfiguration().fixDictionary()).isNotEqualTo(session44.fixDictionary());

        // T-0455: ResetSeqNumFlag=Y only where asked for.
        assertThat(session44.resetSeqNum()).isFalse();
        client.resetSeqNumOnLogon();
        assertThat(client.sessionConfiguration().resetSeqNum()).isTrue();
    }

    @Test
    void onlyATransientLogonFailureWithAttemptsLeftIsTriedAgain() {
        IllegalStateException duplicate = new IllegalStateException("UNABLE_TO_LOGON: DUPLICATE_SESSION");
        IllegalStateException early = new IllegalStateException("Disconnected before session active");

        assertThat(ArtioMarketDataTestClient.retryable(duplicate, 1, 3)).isTrue();
        assertThat(ArtioMarketDataTestClient.retryable(early, 2, 3)).isTrue();
        assertThat(ArtioMarketDataTestClient.retryable(duplicate, 3, 3)).isFalse();
        assertThat(ArtioMarketDataTestClient.retryable(new IllegalStateException("refused"), 1, 3)).isFalse();
        assertThat(ArtioMarketDataTestClient.retryable(new IllegalStateException(), 1, 3)).isFalse();
    }

    @Test
    void aReplayApplicationMessageNeedsFixt11AndIsFramedWithTheNextNumber() {
        assertThatThrownBy(() -> client.requestReplayApplicationMessage("AAPL", 1, 5))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("FIXT.1.1 only");

        client.enableFixt11("9");
        when(session.lastSentMsgSeqNum()).thenReturn(41);
        when(session.trySend(any(), anyInt(), anyInt(), anyInt(), anyLong())).thenReturn(1L);
        client.requestReplayApplicationMessage("AAPL", 1, 5);
        verify(session).trySend(any(), anyInt(), anyInt(), eq(42), anyLong());

        when(session.trySend(any(), anyInt(), anyInt(), anyInt(), anyLong())).thenReturn(-1L);
        assertThatThrownBy(() -> client.requestReplayApplicationMessage("AAPL", 1, 5))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("35=BW");
    }

    @Test
    void anApplicationMessageIsSentAsItIs() {
        client.send(new com.soliscode.market.session.artiogen.builder.TestRequestEncoder().testReqID("X"));
        assertThat(lastSent("1").getString(FixTags.TEST_REQ_ID)).isEqualTo("X");

        sendResult = -1L;
        assertThatThrownBy(() -> client.send(new com.soliscode.market.session.artiogen.builder.TestRequestEncoder()
                .testReqID("Y"))).isInstanceOf(IllegalStateException.class);
        assertThat(client.senderCompId()).isEqualTo("MDCLIENT");
    }

    private FixView lastSent(final String msgType) {
        for (int i = sent.size() - 1; i >= 0; i--) {
            if (msgType.equals(sent.get(i).msgType())) {
                return sent.get(i);
            }
        }
        throw new AssertionError("Nothing of type " + msgType + " sent: " + sent.size());
    }

    private void deliver(final String fields) {
        byte[] bytes = FakeFixVenue.frame(fields);
        client.onMessage(new UnsafeBuffer(bytes), 0, bytes.length, 0, session, 0, 0L, 0L, 0L, new OnMessageInfo());
    }
}
