/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.session.artiogen.builder.ExecutionReportEncoder;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// Tests for [ArtioRfqResponsePoller]. Uses `drainAll()` so each
/// message-building path executes synchronously, then verifies that
/// the per-event-type encoder is handed to `Session.trySend`.
@Tag("unit")
class ArtioRfqResponsePollerTest {

    private static RfqEvent event(final int type, final int targetId) {
        return event(type, targetId, /* status */ 0);
    }

    private static RfqEvent event(final int type, final int targetId, final int status) {
        return event(type, targetId, status, 1L, 99L);
    }

    private static RfqEvent event(final int type, final int targetId, final int status, final long rfqId,
            final long quoteId) {
        return event(type, targetId, status, rfqId, quoteId, 1);
    }

    private static RfqEvent event(final int type, final int targetId, final int status, final long rfqId,
            final long quoteId, final int quoteType) {
        return new RfqEvent() {
            @Override public int eventType()       { return type; }
            @Override public int targetSessionId() { return targetId; }
            @Override public int participantId()   { return targetId; }
            @Override public int status()          { return status; }
            @Override public long rfqId()          { return rfqId; }
            @Override public long quoteId()        { return quoteId; }
            @Override public int instrumentId()    { return 1; }
            @Override public int side()            { return 0; }
            @Override public long price()          { return 100_000_000_000L; }
            @Override public long quantity()       { return 50L; }
            @Override public long offerPrice()     { return 101_000_000_000L; }
            @Override public long bidSize()        { return 50L; }
            @Override public long offerSize()      { return 50L; }
            @Override public long expireTimeMs()   { return 1_000L; }
            @Override public int quoteType()       { return quoteType; }
        };
    }

    private static Session mockSession() {
        Session s = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn("DEALER1");
        when(s.compositeKey()).thenReturn(key);
        // Successful send → non-negative position.
        when(s.trySend(any(Encoder.class))).thenReturn(100L);
        return s;
    }

    @Test
    @DisplayName("poller drains all event types and sends via session")
    void pollerDrainsAllEventTypesAndSendsViaSession() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Session fixSession = mockSession();
        Map<Integer, Session> sessionMap = new HashMap<>();
        sessionMap.put(42, fixSession);

        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessionMap, registry,
                new OeOutboundSender(new Fix44OeStandardPlugin()));

        for (int type = RfqEvent.INVITATION; type <= RfqEvent.REQUEST_ACCEPTED; type++) {
            queue.offer(event(type, 42));
        }
        queue.offer(event(99, 42));  // unknown type → log + skip

        poller.drainAll();

        assertThat(queue.isEmpty()).isTrue();
        verify(fixSession, org.mockito.Mockito.times(9)).trySend(any(Encoder.class));
    }

    @Test
    @DisplayName("poller ignores event when target id not in session map")
    void pollerIgnoresEventWhenTargetIdNotInSessionMap() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Map<Integer, Session> sessionMap = new HashMap<>();
        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessionMap, registry,
                new OeOutboundSender(new Fix44OeStandardPlugin()));

        queue.offer(event(1, 99));
        poller.drainAll();

        assertThat(queue.isEmpty()).isTrue();
    }

    /// T-0305 (#298, api-contracts "RFQ over FIX 4.4", 10): a notice for a dealer that is away is
    /// not kept, so it can never reach the dealer's next session and be taken for a new RFQ's; an
    /// ExecutionReport is kept and sent once a session of its participant is there.
    @Test
    @DisplayName("a notice for a target that is away is not kept but an execution report is")
    void aNoticeForATargetThatIsAwayIsNotKeptButAnExecutionReportIs() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Map<Integer, Session> sessionMap = new HashMap<>();
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessionMap, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        int dealer = 0x10000001;

        queue.offer(event(RfqEvent.INVITATION, dealer, 0, rfqId, 0L));
        queue.offer(event(RfqEvent.DEALER_NOTICE, dealer, 6, rfqId, 0L));
        queue.offer(event(RfqEvent.TRADE_EXECUTED, dealer, 0, rfqId, 5L));
        poller.drainAll();

        Session back = mockSession();
        sessionMap.put(dealer, back);
        poller.retryPending();

        ArgumentCaptor<Encoder> sent = ArgumentCaptor.forClass(Encoder.class);
        verify(back, times(1)).trySend(sent.capture());
        assertThat(sent.getValue()).as("only the fill").isInstanceOf(
                ExecutionReportEncoder.class);
    }

    @Test
    @DisplayName("a refused acceptance gets the orders code for a risk refusal and zero otherwise")
    void aRefusedAcceptanceGetsTheOrdersCodeForARiskRefusalAndZeroOtherwise() {
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(new QueueRfqEventReader(), new HashMap<>(),
                new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));

        // T-0308 (Feature 011 Rule RK): without a mapper, a limit 3, a kill switch or suspension 2.
        assertThat(poller.ordRejReason("Position limit exceeded")).isEqualTo(3);
        assertThat(poller.ordRejReason(com.soliscode.market.api.RfqRiskCheck.DEALER_LIMIT_TEXT)).isEqualTo(3);
        assertThat(poller.ordRejReason("Kill switch active")).isEqualTo(2);
        assertThat(poller.ordRejReason("Firm suspended")).isEqualTo(2);
        assertThat(poller.ordRejReason(com.soliscode.market.api.RfqRiskCheck.DEALER_BLOCKED_TEXT)).isZero();
        assertThat(poller.ordRejReason("Quote no longer active")).isZero();

        // The venue's mapper decides, as for an order (ADR 021).
        poller.setRejectCodeMapper(cause -> cause == com.soliscode.market.api.RejectCause.EXCEEDS_LIMIT ? 99 : 98);
        assertThat(poller.ordRejReason("Daily volume limit exceeded")).isEqualTo(99);
        assertThat(poller.ordRejReason("Kill switch active")).isEqualTo(98);
        assertThat(poller.ordRejReason("Quote no longer active")).isZero();
    }

    @Test
    @DisplayName("a requesters fill reaches its new session found by comp id")
    void aRequestersFillReachesItsNewSessionFoundByCompId() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1, 0, "REQ1");
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, new HashMap<>(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        Map<String, Session> live = new HashMap<>();
        poller.setOfflineRoute(compId -> null, live::get);
        poller.offlineRetryInterval(0L);

        queue.offer(event(RfqEvent.TRADE_EXECUTED, 42, 0, rfqId, 5L));
        poller.drainAll();

        // The requester logs on again, under a new session id.
        Session back = mockSession();
        when(back.isActive()).thenReturn(true);
        live.put("REQ1", back);
        assertThat(poller.retryPending()).isTrue();

        verify(back, times(1)).trySend(any(ExecutionReportEncoder.class));
    }

    /// T-0310 review: a refused acceptance parked for a requester that is away echoes, at its next logon, the
    /// QuoteRespID it refused, though the refused-id slot it came from was cleared by the next event read.
    @Test
    @DisplayName("a parked refusal of a repeated quote resp id echoes it at the requester's next logon")
    void aParkedRefusalOfARepeatedQuoteRespIdEchoesItAtTheRequestersNextLogon() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1, 0, "REQ1");
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, new HashMap<>(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        Map<String, Session> live = new HashMap<>();
        poller.setOfflineRoute(compId -> null, live::get);
        poller.offlineRetryInterval(0L);

        queue.offer(TestRfqEvent.context(42, RfqEvent.CLIENT_ID_QUOTE_RESP_ID, "HIT-DUP", 0L, rfqId));
        queue.offer(event(RfqEvent.RESPONSE_REJECTED, 42, 0, rfqId, 5L));
        queue.offer(event(RfqEvent.RFQ_ENDED, 7, 0, rfqId, 0L)); // read next: the slot is cleared
        poller.drainAll();
        assertThat(ids.refusedClientId(42, RfqEvent.CLIENT_ID_QUOTE_RESP_ID)).isNull();

        Session back = mockSession();
        when(back.isActive()).thenReturn(true);
        live.put("REQ1", back);
        assertThat(poller.retryPending()).isTrue();

        ArgumentCaptor<Encoder> sent = ArgumentCaptor.forClass(Encoder.class);
        verify(back, times(1)).trySend(sent.capture());
        assertThat(fix(sent.getValue())).contains("|35=8|", "|150=8|", "|11=HIT-DUP|", "|693=HIT-DUP|");
    }

    @Test
    @DisplayName("the pending retry asks the offline route only once its interval has passed")
    void thePendingRetryAsksTheOfflineRouteOnlyOnceItsIntervalHasPassed() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1, 0, "REQ1");
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, new HashMap<>(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        int[] asked = new int[1];
        poller.setOfflineRoute(compId -> {
            asked[0]++;
            return null;
        }, compId -> null);
        poller.offlineRetryInterval(Duration.ofHours(1).toNanos());

        queue.offer(event(RfqEvent.TRADE_EXECUTED, 42, 0, rfqId, 5L));
        poller.drainAll();
        assertThat(asked[0]).as("on arrival").isEqualTo(1);

        assertThat(poller.retryPending()).isFalse();
        assertThat(poller.retryPending()).isFalse();
        assertThat(asked[0]).as("not again within the interval").isEqualTo(1);
    }

    @Test
    @DisplayName("an event for a target with no session is never sent to a session of the same firm id")
    void anEventForATargetWithNoSessionIsNeverSentToASessionOfTheSameFirmId() {
        // T-0301 (#292): the poller used to fall back to a session whose firm id equalled the
        // target, so an event for a target id that was not a logged-on session (the winning
        // dealer's fill under ANONYMOUS went to such an id) could reach another participant.
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Session fixSession = mockSession();
        Map<Integer, Session> sessionMap = new HashMap<>();
        sessionMap.put(5, fixSession);
        SessionRegistry registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo(
                "MARKET", "DEALER1", 6, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), false));
        registry.bindSessionId(5, Objects.requireNonNull(registry.get("MARKET", "DEALER1")));
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessionMap, registry,
                new OeOutboundSender(new Fix44OeStandardPlugin()));

        queue.offer(event(2, 6));
        poller.drainAll();

        verifyNoInteractions(fixSession);
    }

    @Test
    @DisplayName("the requester sees its own quote req id and the venues quote ids")
    void theRequesterSeesItsOwnQuoteReqIdAndTheVenuesQuoteIds() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(new QueueRfqEventReader(), Map.of(),
                new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);

        RfqEvent toRequester = event(2, 42, 0, rfqId, quoteId);
        assertThat(poller.quoteReqIdFor(toRequester)).isEqualTo("MY-QR");
        assertThat(poller.quoteIdFor(toRequester)).isEqualTo("Q" + quoteId);

        RfqEvent toDealer = event(2, 7, 0, rfqId, quoteId);
        assertThat(poller.quoteReqIdFor(toDealer)).isEqualTo("R" + rfqId);
        assertThat(poller.quoteIdFor(toDealer)).isEqualTo("DLR-Q");

        assertThat(poller.quoteIdFor(event(2, 7, 0, rfqId, 0L))).as("no quote").isNull();
    }

    @Test
    @DisplayName("session map returns live reference")
    void sessionMapReturnsLiveReference() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Map<Integer, Session> sessionMap = new HashMap<>();
        sessionMap.put(1, mockSession());
        SessionRegistry registry = new SessionRegistry();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessionMap, registry,
                new OeOutboundSender(new Fix44OeStandardPlugin()));

        assertThat(poller.sessionMap()).isSameAs(sessionMap);
    }

    /// T-0363: what a requester's disconnect ended is reported on its new logon (a new session id, the
    /// same CompID) under its own QuoteReqID; an open RFQ carries when quoting closes; a dealer's
    /// withdrawn quote its own QuoteID and the reason; a QuoteStatus 9 answer the QuoteID named.
    @Test
    @DisplayName("a status report names the ids the participant knows on a new logon")
    void aStatusReportNamesTheIdsTheParticipantKnowsOnANewLogon() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1, 0, "REQ1");
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);
        long ref = seed.statusRequest("SR-1");
        ArtioRfqResponsePoller poller = pollerWith(ids);

        String ended = ArtioOutboundTestSupport.encode(poller.buildStatusReport(
                reportEvent(43, rfqId, 0L, 6, 0L, "Requester disconnected", ref), "REQ1")).toString();
        assertThat(ended).contains("649=SR-1", "131=MY-QR", "117=R" + rfqId, "297=6", "58=Requester disconnected");

        // Another participant's session with the same session id is not told the requester's ids.
        String other = ArtioOutboundTestSupport.encode(poller.buildStatusReport(
                reportEvent(43, rfqId, 0L, 0, 0L, "", ref), "OTHER")).toString();
        assertThat(other).contains("131=R" + rfqId).doesNotContain("MY-QR");

        String open = ArtioOutboundTestSupport.encode(poller.buildStatusReport(
                reportEvent(42, rfqId, 0L, 0, 4_102_358_400_000L, "", ref), "REQ1")).toString();
        assertThat(open).contains("131=MY-QR", "117=R" + rfqId, "297=0", "126=20991231-00:00:00.000")
                .doesNotContain("\u000158=");

        String withdrawn = ArtioOutboundTestSupport.encode(poller.buildStatusReport(
                reportEvent(7, rfqId, quoteId, 6, 0L, "Quote withdrawn: the dealer disconnected", ref), "DLR"))
                .toString();
        assertThat(withdrawn).contains("131=R" + rfqId, "117=DLR-Q", "297=6");

        // To the requester on its new logon, a quote is named by the venue's QuoteID, never the dealer's.
        String shown = ArtioOutboundTestSupport.encode(poller.buildStatusReport(
                reportEvent(43, rfqId, quoteId, 0, 0L, "", ref), "REQ1")).toString();
        assertThat(shown).contains("117=Q" + quoteId).doesNotContain("DLR-Q");

        long named = seed.statusRequest(0, "SR-2", "Q" + quoteId);
        String notFound = ArtioOutboundTestSupport.encode(poller.buildStatusReport(
                reportEvent(43, 0L, 0L, 9, 0L, "", named), "REQ1")).toString();
        assertThat(notFound).contains("649=SR-2", "117=Q" + quoteId, "297=9",
                "58=" + ArtioRfqResponsePoller.NOTHING_FOUND);

        // A session naming an RFQ it has no part in learns nothing of it: no QuoteReqID, no Symbol.
        long stranger = seed.statusRequest(0, "SR-3", "R" + rfqId);
        String strangers = ArtioOutboundTestSupport.encode(poller.buildStatusReport(
                strangerEvent(stranger), "OTHER")).toString();
        assertThat(strangers).contains("649=SR-3", "117=R" + rfqId, "297=9", "55=" + RfqIds.NO_SYMBOL)
                .doesNotContain("\u0001131=");
    }

    /// The engine's QuoteStatus 9: no RFQ, no quote, no instrument.
    private static RfqEvent strangerEvent(final long ref) {
        return new RfqEvent() {
            @Override public int eventType()       { return RfqEvent.STATUS_REPORT; }
            @Override public int targetSessionId() { return 99; }
            @Override public int participantId()   { return 99; }
            @Override public int status()          { return 9; }
            @Override public long rfqId()          { return 0L; }
            @Override public long quoteId()        { return 0L; }
            @Override public int instrumentId()    { return 0; }
            @Override public int side()            { return 0; }
            @Override public long price()          { return 0L; }
            @Override public long quantity()       { return 0L; }
            @Override public long requestRef()     { return ref; }
        };
    }

    private static RfqEvent reportEvent(final int target, final long rfqId, final long quoteId, final int status,
            final long expireTimeMs, final String text, final long ref) {
        return new RfqEvent() {
            @Override public int eventType()       { return RfqEvent.STATUS_REPORT; }
            @Override public int targetSessionId() { return target; }
            @Override public int participantId()   { return target; }
            @Override public int status()          { return status; }
            @Override public long rfqId()          { return rfqId; }
            @Override public long quoteId()        { return quoteId; }
            @Override public int instrumentId()    { return 1; }
            @Override public int side()            { return 0; }
            @Override public long price()          { return 0L; }
            @Override public long quantity()       { return 0L; }
            @Override public long expireTimeMs()   { return expireTimeMs; }
            @Override public String text()         { return text; }
            @Override public long requestRef()     { return ref; }
        };
    }

    /// T-0303: an answer to a QuoteStatusRequest echoes its QuoteStatusReqID and names the quote as
    /// the session knows it; with no quote it is QuoteStatus 9.
    @Test
    @DisplayName("a status report echoes the quote status req id")
    void aStatusReportEchoesTheQuoteStatusReqId() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);
        long ref = seed.statusRequest("SR-1");
        ArtioRfqResponsePoller poller = pollerWith(ids);

        String toDealer = ArtioOutboundTestSupport.encode(
                poller.buildStatusReport(statusEvent(7, rfqId, quoteId, 0, ref))).toString();
        assertThat(toDealer).contains("649=SR-1", "131=R" + rfqId, "117=DLR-Q", "297=0", "132=100", "133=101");

        String none = ArtioOutboundTestSupport.encode(
                poller.buildStatusReport(statusEvent(42, 0L, 0L, 9, ref))).toString();
        // T-0351: FIX 4.4 requires QuoteID and the Instrument: with no quote, no RFQ and no instrument,
        // R0 and [N/A]; with an RFQ, its id and its instrument.
        assertThat(none).contains("649=SR-1", "297=9", "58=" + ArtioRfqResponsePoller.NOTHING_FOUND,
                "117=" + RfqIds.NO_RFQ_ID, "55=" + RfqIds.NO_SYMBOL);

        String noQuoteOnRfq = ArtioOutboundTestSupport.encode(
                poller.buildStatusReport(statusEvent(42, rfqId, 0L, 9, ref))).toString();
        assertThat(noQuoteOnRfq).contains("131=MY-QR", "117=R" + rfqId, "297=9", "55=1");
    }

    /// T-0303: a refused acceptance is an ExecutionReport reject echoing the hit's QuoteRespID.
    @Test
    @DisplayName("a refused acceptance is an execution report reject")
    void aRefusedAcceptanceIsAnExecutionReportReject() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long first = seed.response("HIT-9");
        long second = seed.response("HIT-10");
        ArtioRfqResponsePoller poller = pollerWith(ids);

        // Two acceptances in flight: each answer echoes the QuoteRespID of the one it answers.
        String er = ArtioOutboundTestSupport.encode(poller.buildResponseRejected(
                withRef(event(RfqEvent.RESPONSE_REJECTED, 42, 0, rfqId, 5L), first))).toString();
        String fill = ArtioOutboundTestSupport.encode(poller.buildTradeExecuted(
                withRef(event(RfqEvent.TRADE_EXECUTED, 42, 0, rfqId, 5L), second))).toString();

        assertThat(er).contains("35=8", "150=8", "39=8", "40=D", "103=0", "11=HIT-9", "693=HIT-9", "54=1");
        assertThat(fill).contains("150=F", "11=HIT-10", "693=HIT-10");
    }

    private static RfqBestExecutionEvent bestExecution(final long rfqId) {
        return new RfqBestExecutionEvent(new RfqBestExecution(1L, rfqId, 1, 0, 50L, 1, 7, 0, 0, 0, 0, "BEST_PRICE",
                1_000L, 0L, 2_000L, 1_000L, RfqBestExecutionView.OUTCOME_EXPIRED, "No quotes", 0L, 0L, 0L, 0L, 0L,
                0L, 1, 1, 0, 0, 0, 0, false, null, null, null, List.of(), List.of()), 11);
    }

    /// T-0309 (RQ-9): a best-execution record is never sent, live or at start-up, even with a session
    /// at target 0; it goes to the best-execution listeners (audit's feed) once.
    @Test
    @DisplayName("a best execution record is never sent and reaches the listeners live and at start up")
    void aBestExecutionRecordIsNeverSentAndReachesTheListenersLiveAndAtStartUp() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Session fixSession = mockSession();
        Map<Integer, Session> sessionMap = new HashMap<>();
        sessionMap.put(0, fixSession);
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessionMap, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        List<RfqBestExecution> heard = new ArrayList<>();
        poller.addBestExecutionListener(heard::add);

        queue.offer(bestExecution(5L));
        assertThat(poller.catchUp()).isZero();
        queue.offer(bestExecution(6L));
        poller.drainAll();

        verify(fixSession, org.mockito.Mockito.never()).trySend(any(Encoder.class));
        assertThat(heard).extracting(RfqBestExecution::rfqId).containsExactly(5L, 6L);
    }

    /// T-0303 (Feature 011 Rule DC-3): the engine's report that a dealer's quotes are withdrawn opens
    /// its logon gate; nothing is sent.
    @Test
    @DisplayName("withdrawals done opens the dealers logon gate")
    void withdrawalsDoneOpensTheDealersLogonGate() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, new HashMap<>(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        RfqIds ids = new RfqIds(4);
        new RfqIdsSeed(ids).participant(3, "DLR3");
        poller.setRfqIds(ids);
        RfqLogonGate gate = new RfqLogonGate();
        gate.withdrawing("DLR3");
        poller.setRfqLogonGate(gate);

        queue.offer(event(RfqEvent.WITHDRAWALS_DONE, 9)); // ADR 065: a participant the journal never named
        queue.offer(event(RfqEvent.WITHDRAWALS_DONE, 3)); // ADR 065: by its participant number's CompID
        poller.drainAll();

        assertThat(gate.isPending("DLR3")).isFalse();
    }

    /// T-0303: an RFQ ExecutionReport whose target has no session goes to the participant's session
    /// held offline (the requester by the CompID its RFQ keeps, a dealer by its dealer id), or to its
    /// live session when it has logged on again under a new session id.
    @Test
    @DisplayName("an execution report for an absent target finds the participants other session")
    void anExecutionReportForAnAbsentTargetFindsTheParticipantsOtherSession() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1, 0, "BUYER");
        ArtioRfqResponsePoller poller = pollerWith(ids);
        Session heldBuyer = mockSession();
        Session liveBuyer = mockSession();
        Session heldDealer = mockSession();
        Map<String, Session> held = new HashMap<>(Map.of("BUYER", heldBuyer, "DEALER1", heldDealer));
        seed.participant(0x10000001, "DEALER1");
        poller.setOfflineRoute(held::get, compId -> "BUYER".equals(compId) ? liveBuyer : null);

        RfqEvent toRequester = event(RfqEvent.TRADE_EXECUTED, 42, 0, rfqId, 5L);
        when(liveBuyer.isActive()).thenReturn(true);
        assertThat(poller.offlineSessionOf(toRequester)).as("logged on again: its live session")
                .isSameAs(liveBuyer);
        when(liveBuyer.isActive()).thenReturn(false);
        assertThat(poller.offlineSessionOf(toRequester)).as("away: its session held offline").isSameAs(heldBuyer);
        assertThat(poller.offlineSessionOf(event(RfqEvent.TRADE_EXECUTED, 0x10000001, 0, rfqId, 5L)))
                .isSameAs(heldDealer);

        // Not held, and its new logon becomes active while the holder is asked: the live session.
        held.remove("BUYER");
        when(liveBuyer.isActive()).thenReturn(false, true);
        assertThat(poller.offlineSessionOf(toRequester)).isSameAs(liveBuyer);
        assertThat(poller.offlineSessionOf(event(RfqEvent.TRADE_EXECUTED, 0x10000099, 0, rfqId, 5L)))
                .as("no participant known").isNull();
    }

    private static RfqEvent withRef(final RfqEvent base, final long ref) {
        return new RfqEvent() {
            @Override public int eventType()       { return base.eventType(); }
            @Override public int targetSessionId() { return base.targetSessionId(); }
            @Override public int participantId()   { return base.participantId(); }
            @Override public int status()          { return base.status(); }
            @Override public long rfqId()          { return base.rfqId(); }
            @Override public long quoteId()        { return base.quoteId(); }
            @Override public int instrumentId()    { return base.instrumentId(); }
            @Override public int side()            { return base.side(); }
            @Override public long price()          { return base.price(); }
            @Override public long quantity()       { return base.quantity(); }
            @Override public long requestRef()     { return ref; }
        };
    }

    private static RfqEvent statusEvent(final int target, final long rfqId, final long quoteId, final int status,
            final long ref) {
        RfqEvent base = event(RfqEvent.STATUS_REPORT, target, status, rfqId, quoteId);
        return new RfqEvent() {
            @Override public int eventType()       { return base.eventType(); }
            @Override public int targetSessionId() { return base.targetSessionId(); }
            @Override public int participantId()   { return base.participantId(); }
            @Override public int status()          { return base.status(); }
            @Override public long rfqId()          { return base.rfqId(); }
            @Override public long quoteId()        { return base.quoteId(); }
            @Override public int instrumentId()    { return quoteId > 0 ? 1 : 0; }
            @Override public int side()            { return 0; }
            @Override public long price()          { return quoteId > 0 ? base.price() : 0L; }
            @Override public long quantity()       { return base.quantity(); }
            @Override public long offerPrice()     { return quoteId > 0 ? base.offerPrice() : 0L; }
            @Override public long bidSize()        { return base.bidSize(); }
            @Override public long offerSize()      { return base.offerSize(); }
            @Override public long requestRef()     { return ref; }
        };
    }

    private ArtioRfqResponsePoller pollerWith(final RfqIds ids) {
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(new QueueRfqEventReader(), Map.of(),
                new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        return poller;
    }

    @Test
    @DisplayName("the invitation is a quote request with the instrument side quantity and expiry")
    void theInvitationIsAQuoteRequestWithTheInstrumentSideQuantityAndExpiry() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        ArtioRfqResponsePoller poller = pollerWith(ids);

        String fix = fix(poller.buildInvitation(event(RfqEvent.INVITATION, 7, 0, rfqId, 0L)));

        assertThat(fix).contains("|35=R|", "|131=R" + rfqId + "|", "|55=1|", "|54=1|", "|38=50|",
                "|126=19700101-00:00:01.000|", "|58=Invitation to quote|", "|537=1|");
    }

    /// T-0342: the invitation carries the QuoteType the requester asked for.
    @Test
    @DisplayName("the invitation to an indicative request carries quote type 0")
    void theInvitationToAnIndicativeRequestCarriesQuoteType0() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);

        String fix = fix(pollerWith(ids).buildInvitation(event(RfqEvent.INVITATION, 7, 0, rfqId, 0L, 0)));

        assertThat(fix).contains("|35=R|", "|537=0|").doesNotContain("|537=1|");
    }

    @Test
    @DisplayName("a presented quote is a quote under the venues quote id with both sides")
    void aPresentedQuoteIsAQuoteUnderTheVenuesQuoteIdWithBothSides() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);

        String fix = fix(pollerWith(ids).buildPresentedQuote(event(RfqEvent.QUOTE_PRESENTED, 42, 0, rfqId, quoteId)));

        assertThat(fix).contains("|35=S|", "|131=MY-QR|", "|117=Q" + quoteId + "|", "|132=100|", "|133=101|",
                "|134=50|", "|135=50|", "|537=1|", "|62=19700101-00:00:01.000|");
    }

    @Test
    @DisplayName("the requesters fill echoes its hit and is marked previously quoted")
    void theRequestersFillEchoesItsHitAndIsMarkedPreviouslyQuoted() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);
        long ref = seed.response("HIT-1");
        ArtioRfqResponsePoller poller = pollerWith(ids);

        String requester = fix(poller.buildTradeExecuted(
                withRef(event(RfqEvent.TRADE_EXECUTED, 42, 0, rfqId, quoteId), ref)));
        String dealer = fix(poller.buildTradeExecuted(event(RfqEvent.TRADE_EXECUTED, 7, 0, rfqId, quoteId)));

        assertThat(requester).contains("|35=8|", "|11=HIT-1|", "|693=HIT-1|", "|40=D|", "|150=F|", "|55=1|",
                "|38=50|", "|32=50|", "|31=100|", "|37=R" + rfqId + "-1|",
                "|17=" + ArtioRfqResponsePoller.RFQ_EXEC_ID_STREAM + "|");
        assertThat(requester).containsPattern("\\|75=\\d{8}\\|").containsPattern("\\|60=\\d{8}-");
        assertThat(dealer).contains("|11=DLR-Q|", "|37=R" + rfqId + "-2|").doesNotContain("|693=");
    }

    /// T-0351: FIX 4.4's QuoteResponse has no QuoteReqID; the dealer's own QuoteID names the quote.
    @Test
    @DisplayName("a dealer notice is a quote response with the dealers own quote id and no quote req id")
    void aDealerNoticeIsAQuoteResponseWithTheDealersOwnQuoteIdAndNoQuoteReqId() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);

        String fix = fix(pollerWith(ids).buildDealerNotice(event(RfqEvent.DEALER_NOTICE, 7, 5, rfqId, quoteId)));

        assertThat(fix).contains("|35=AJ|", "|117=DLR-Q|", "|694=5|", "|55=1|").doesNotContain("|131=");
    }

    /// A dealer notice of the QuoteRespType given, with these prices.
    private static RfqEvent notice(final int respType, final long rfqId, final long quoteId, final long price,
                                   final long offer) {
        RfqEvent base = event(RfqEvent.DEALER_NOTICE, 7, respType, rfqId, quoteId);
        return new RfqEvent() {
            @Override public int eventType()       { return base.eventType(); }
            @Override public int targetSessionId() { return base.targetSessionId(); }
            @Override public int participantId()   { return base.participantId(); }
            @Override public int status()          { return base.status(); }
            @Override public long rfqId()          { return base.rfqId(); }
            @Override public long quoteId()        { return base.quoteId(); }
            @Override public int instrumentId()    { return base.instrumentId(); }
            @Override public int side()            { return 0; }
            @Override public long price()          { return price; }
            @Override public long quantity()       { return 0L; }
            @Override public long offerPrice()     { return offer; }
            @Override public long bidSize()        { return 0L; }
            @Override public long offerSize()      { return 0L; }
            @Override public long expireTimeMs()   { return 0L; }
            @Override public int quoteType()       { return 0; }
            @Override public String text()         { return respType == 4 ? "Cover" : "Done away"; }
        };
    }

    /// T-0314 (RQ-14): under dealer-feedback BEST a cover or done-away notice carries the traded price
    /// as Price (44), and never BidPx or OfferPx.
    @Test
    @DisplayName("a cover or done away notice carries the traded price as price and no bid or offer")
    void aCoverOrDoneAwayNoticeCarriesTheTradedPriceAsPriceAndNoBidOrOffer() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);
        ArtioRfqResponsePoller poller = pollerWith(ids);

        String cover = fix(poller.buildDealerNotice(notice(4, rfqId, quoteId, 100_000_000_000L, 0L)));
        String doneAway = fix(poller.buildDealerNotice(notice(5, rfqId, quoteId, 100_000_000_000L, 0L)));

        assertThat(cover).contains("|694=4|", "|44=100|", "|58=Cover|").doesNotContain("|132=", "|133=");
        assertThat(doneAway).contains("|694=5|", "|44=100|", "|58=Done away|").doesNotContain("|132=", "|133=");
    }

    /// T-0314: without a price (every level but BEST) the notice has no Price. T-0357: a counter on a buy
    /// request carries its price as Price (44) and the side, not BidPx and OfferPx (those only on a two-way
    /// request, ArtioRfqResponsePollerCounterTest).
    @Test
    @DisplayName("a notice with no price has no price field and a counter carries its price")
    void aNoticeWithNoPriceHasNoPriceFieldAndACounterCarriesItsPrice() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);
        ArtioRfqResponsePoller poller = pollerWith(ids);

        String cover = fix(poller.buildDealerNotice(notice(4, rfqId, quoteId, 0L, 0L)));
        String counter = fix(poller.buildDealerNotice(notice(2, rfqId, quoteId, 100_000_000_000L,
                101_000_000_000L)));

        assertThat(cover).contains("|694=4|").doesNotContain("|44=", "|132=", "|133=");
        assertThat(counter).contains("|694=2|", "|44=100|", "|54=1|").doesNotContain("|132=", "|133=");
    }

    /// T-0351: a notice naming no quote (the engine sends none) still carries a QuoteID: the RFQ's.
    @Test
    @DisplayName("a dealer notice without a quote carries the rfqs id as quote id")
    void aDealerNoticeWithoutAQuoteCarriesTheRfqsIdAsQuoteId() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);

        String fix = fix(pollerWith(ids).buildDealerNotice(event(RfqEvent.DEALER_NOTICE, 7, 6, rfqId, 0L)));

        assertThat(fix).contains("|35=AJ|", "|117=R" + rfqId + "|").doesNotContain("|131=");
    }

    @Test
    @DisplayName("a refused request is a quote request reject with its reason")
    void aRefusedRequestIsAQuoteRequestRejectWithItsReason() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);

        String fix = fix(pollerWith(ids).buildRequestReject(event(RfqEvent.REQUEST_REJECTED, 42, 8, rfqId, 0L)));

        assertThat(fix).contains("|35=AG|", "|131=MY-QR|", "|658=8|", "|55=1|");
    }

    /// T-0351: a report about the whole RFQ carries the RFQ's id as QuoteID (FIX 4.4 requires one)
    /// and its instrument, found from the RFQ when the event has none.
    @Test
    @DisplayName("the rfqs end is a status report with the rfqs id as quote id")
    void theRfqsEndIsAStatusReportWithTheRfqsIdAsQuoteId() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);

        String fix = fix(pollerWith(ids).buildQuoteStatus(event(RfqEvent.RFQ_ENDED, 42, 7, rfqId, 99L), false));

        assertThat(fix).contains("|35=AI|", "|131=MY-QR|", "|117=R" + rfqId + "|", "|297=7|", "|55=1|");
    }

    /// T-0351: a dealer without a quote is told the RFQ's end the same way, under the venue's ids.
    @Test
    @DisplayName("the rfqs end to a dealer names the rfq by the venues id")
    void theRfqsEndToADealerNamesTheRfqByTheVenuesId() {
        RfqIds ids = new RfqIds(4);
        RfqIdsSeed seed = new RfqIdsSeed(ids);
        long rfqId = seed.openRfq(42, "MY-QR", 1);

        String fix = fix(pollerWith(ids).buildQuoteStatus(event(RfqEvent.RFQ_ENDED, 7, 4, rfqId, 0L), false));

        assertThat(fix).contains("|35=AI|", "|131=R" + rfqId + "|", "|117=R" + rfqId + "|", "|297=4|")
                .doesNotContain("MY-QR");
    }

    /// ADR 065: a dealer's cancel naming a QuoteID the engine does not know is answered with that QuoteID,
    /// from the refused command's context record the engine journals before the answer.
    @Test
    @DisplayName("an unknown quote ids cancel is answered with the quote id sent")
    void anUnknownQuoteIdsCancelIsAnsweredWithTheQuoteIdSent() {
        RfqIds ids = new RfqIds(4);
        new RfqIdsSeed(ids).participant(7, "DLR");
        ids.onJournaled(TestRfqEvent.context(7, RfqEvent.CLIENT_ID_QUOTE_ID, "Q-X", 0L, 0L));
        RfqEvent answer = event(RfqEvent.QUOTE_STATUS, 7, 9, 0L, 0L);
        ids.onJournaled(answer);

        String fix = fix(pollerWith(ids).buildQuoteStatus(answer, true));

        assertThat(fix).contains("|35=AI|", "|117=Q-X|", "|297=9|").doesNotContain("|117=R0|");
    }

    private static String fix(final Encoder enc) {
        return "|" + ArtioOutboundTestSupport.encode(enc).toString().replace('\u0001', '|');
    }

    @Test
    @DisplayName("T-0614: on rfq's cluster an execution's ExecID and trade id come from its output record's identity")
    void onRfqsClusterTheIdsComeFromTheRecord() {
        TestRfqEvent offCluster = TestRfqEvent.of(RfqEvent.TRADE_EXECUTED).trade(42L);
        assertThat(ArtioRfqResponsePoller.execId(offCluster, 7L))
                .isEqualTo(Long.toString(ArtioRfqResponsePoller.RFQ_EXEC_ID_STREAM | 7L));
        assertThat(ArtioRfqResponsePoller.tradeId(offCluster)).isEqualTo("42");

        TestRfqEvent onCluster = TestRfqEvent.of(RfqEvent.TRADE_EXECUTED).trade(42L).record(9L, 0xABCDEFL);
        assertThat(ArtioRfqResponsePoller.execId(onCluster, 7L))
                .isEqualTo(com.soliscode.market.api.VenueIds.execId(0xABCDEFL, 15, 9L));
        assertThat(ArtioRfqResponsePoller.tradeId(onCluster))
                .isEqualTo(com.soliscode.market.api.VenueIds.tradeId(0xABCDEFL, 42L));
    }
}
