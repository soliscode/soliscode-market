/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0355 (Feature 011 design "Lists", "The response poller"): RFQ lists in [ArtioRfqResponsePoller]:
/// a group of events sent as one message, the reported position held while a group is open, a group
/// cut short, and the list's id on the messages dealers are sent.
@Tag("unit")
class RfqListPollerTest {

    private static final int REQUESTER = 42;
    private static final int DEALER = 0x10000001;

    private final QueueRfqEventReader queue = new QueueRfqEventReader();
    private final Map<Integer, Session> sessions = new HashMap<>();
    private final RfqIds ids = new RfqIds(16);
    private final RfqIdsSeed seed = new RfqIdsSeed(ids);
    private final Session requester = mockSession("REQ1");
    private final Session dealer = mockSession("DEALER1");
    private final ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessions, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));

    RfqListPollerTest() {
        sessions.put(REQUESTER, requester);
        sessions.put(DEALER, dealer);
        poller.setRfqIds(ids);
    }

    @Test
    @DisplayName("a dealer's invitations to a whole list are one quote request with the list's id")
    void aDealersInvitationsToAWholeListAreOneQuoteRequestWithTheListsId() {
        RfqIds.RfqList list = list(true, 3);
        for (int i = 0; i < 3; i++) {
            queue.offer(line(RfqEvent.INVITATION, DEALER, 0, list.lineRfqId(i), list.lineInstrument(i), i, 3, ""));
        }

        poller.drainAll();

        String fix = sentOnce(dealer);
        assertThat(fix).contains("|35=R|", "|131=L" + list.listId() + "|", "|146=3|", "|55=1|", "|55=2|",
                "|55=3|", "|58=Invitation to quote|").doesNotContain("|644=");
        verify(requester, never()).trySend(any(Encoder.class));
    }

    @Test
    @DisplayName("the reported position stays before a group until it is sent")
    void theReportedPositionStaysBeforeAGroupUntilItIsSent() {
        RfqIds.RfqList list = list(true, 3);
        queue.offer(line(RfqEvent.INVITATION, DEALER, 0, list.lineRfqId(0), 1, 0, 3, ""));
        queue.offer(line(RfqEvent.INVITATION, DEALER, 0, list.lineRfqId(1), 2, 1, 3, ""));
        poller.drainAll();
        assertThat(poller.reported()).as("held before the group's first event").isZero();
        verify(dealer, never()).trySend(any(Encoder.class));

        queue.offer(line(RfqEvent.INVITATION, DEALER, 0, list.lineRfqId(2), 3, 2, 3, ""));
        poller.drainAll();

        assertThat(poller.reported()).isEqualTo(3L);
        verify(dealer, times(1)).trySend(any(Encoder.class));
    }

    @Test
    @DisplayName("a list refused as a whole is one quote request reject naming every line")
    void aListRefusedAsAWholeIsOneQuoteRequestRejectNamingEveryLine() {
        RfqIds.RfqList list = list(false, 2);
        String text = "Line 2: No eligible dealers for this instrument";
        queue.offer(line(RfqEvent.REQUEST_REJECTED, REQUESTER, 8, list.lineRfqId(0), 1, 0, 2, text));
        queue.offer(line(RfqEvent.REQUEST_REJECTED, REQUESTER, 8, list.lineRfqId(1), 2, 1, 2, text));

        poller.drainAll();

        assertThat(sentOnce(requester)).contains("|35=AG|", "|131=LIST-QR|", "|658=8|", "|146=2|", "|55=1|",
                "|55=2|", "|58=" + text + "|");
    }

    @Test
    @DisplayName("an event that does not continue a group drops its invitations and sends its refusals")
    void anEventThatDoesNotContinueAGroupDropsItsInvitationsAndSendsItsRefusals() {
        RfqIds.RfqList whole = list(true, 3);
        queue.offer(line(RfqEvent.INVITATION, DEALER, 0, whole.lineRfqId(0), 1, 0, 3, ""));
        queue.offer(line(RfqEvent.INVITATION, DEALER, 0, whole.lineRfqId(1), 2, 1, 3, ""));
        queue.offer(line(RfqEvent.RFQ_ENDED, DEALER, 6, whole.lineRfqId(0), 1, 0, 0, "Venue restarted"));

        poller.drainAll();

        assertThat(sentOnce(dealer)).as("only the interrupting event").contains("|35=AI|", "|297=6|");
        assertThat(poller.reported()).isEqualTo(3L);

        RfqIds.RfqList refused = list(false, 3, "LIST-QR2");
        queue.offer(line(RfqEvent.REQUEST_REJECTED, REQUESTER, 99, refused.lineRfqId(0), 1, 0, 3, "Line 1: x"));
        queue.offer(line(RfqEvent.REQUEST_ACCEPTED, REQUESTER, 0, 999L, 9, 0, 0, ""));
        poller.drainAll();

        ArgumentCaptor<Encoder> sent = ArgumentCaptor.forClass(Encoder.class);
        verify(requester, times(2)).trySend(sent.capture());
        assertThat(fix(sent.getAllValues().get(0))).as("the refusals as far as they got")
                .contains("|35=AG|", "|131=LIST-QR2|", "|146=1|", "|55=1|");
        assertThat(fix(sent.getAllValues().get(1))).contains("|35=AI|");
    }

    /// T-0617 (ADR 067, section 2): a record is read once it is recorded, so a group the start-up's catch-up ends
    /// part way through is held for the live reading to complete, not cut short; the reported position stays before
    /// it meanwhile.
    @Test
    @DisplayName("a group the catch up ends part way through is held and completed by the live reading")
    void aGroupTheCatchUpEndsPartWayThroughIsHeldAndCompletedByTheLiveReading() {
        RfqIds.RfqList list = list(true, 2);
        queue.offer(line(RfqEvent.INVITATION, DEALER, 0, list.lineRfqId(0), 1, 0, 2, ""));

        assertThat(poller.catchUp()).isZero();
        verify(dealer, never()).trySend(any(Encoder.class));
        assertThat(poller.reported()).as("held before the group's first event").isZero();

        queue.offer(line(RfqEvent.INVITATION, DEALER, 0, list.lineRfqId(1), 2, 1, 2, ""));
        poller.drainAll();

        assertThat(sentOnce(dealer)).contains("|35=R|", "|146=2|");
        assertThat(poller.reported()).isEqualTo(2L);
    }

    @Test
    @DisplayName("refusals the catch up ends part way through are held and sent whole")
    void refusalsTheCatchUpEndsPartWayThroughAreHeldAndSentWhole() {
        RfqIds.RfqList list = list(false, 3);
        queue.offer(line(RfqEvent.REQUEST_REJECTED, REQUESTER, 8, list.lineRfqId(0), 1, 0, 3, "Line 3: y"));
        queue.offer(line(RfqEvent.REQUEST_REJECTED, REQUESTER, 8, list.lineRfqId(1), 2, 1, 3, "Line 3: y"));

        poller.catchUp();
        verify(requester, never()).trySend(any(Encoder.class));

        queue.offer(line(RfqEvent.REQUEST_REJECTED, REQUESTER, 8, list.lineRfqId(2), 3, 2, 3, "Line 3: y"));
        poller.drainAll();

        assertThat(sentOnce(requester)).contains("|35=AG|", "|131=LIST-QR|", "|146=3|", "|55=1|", "|55=2|", "|55=3|");
        assertThat(poller.reported()).isEqualTo(3L);
    }

    @Test
    @DisplayName("a per line invitation carries the list's id in rfq req id unless turned off")
    void aPerLineInvitationCarriesTheListsIdInRfqReqIdUnlessTurnedOff() {
        RfqIds.RfqList list = list(false, 2);
        RfqEvent invitation = line(RfqEvent.INVITATION, DEALER, 0, list.lineRfqId(1), 2, 0, 0, "");

        assertThat(fix(poller.buildInvitation(invitation)))
                .contains("|131=R" + list.lineRfqId(1) + "|", "|644=L" + list.listId() + "|", "|146=1|");

        poller.setPerLineListId(false);
        assertThat(fix(poller.buildInvitation(invitation))).doesNotContain("|644=");
    }

    @Test
    @DisplayName("a single request's invitation carries no rfq req id")
    void aSingleRequestsInvitationCarriesNoRfqReqId() {
        long rfqId = seed.openRfq(REQUESTER, "ONE", 1);

        assertThat(fix(poller.buildInvitation(line(RfqEvent.INVITATION, DEALER, 0, rfqId, 1, 0, 0, ""))))
                .contains("|131=R" + rfqId + "|").doesNotContain("|644=");
    }

    @Test
    @DisplayName("a dealer is told about a whole list's line under the list's id")
    void aDealerIsToldAboutAWholeListsLineUnderTheListsId() {
        RfqIds.RfqList list = list(true, 2);
        long line = list.lineRfqId(1);
        String listId = "|131=L" + list.listId() + "|";
        String lineId = "|117=R" + line + "|";

        assertThat(fix(poller.buildQuoteStatus(line(RfqEvent.QUOTE_STATUS, DEALER, 6, line, 2, 0, 0, "Done away"),
                true))).as("done away").contains(listId, lineId, "|55=2|");
        assertThat(fix(poller.buildQuoteStatus(line(RfqEvent.RFQ_ENDED, DEALER, 7, line, 2, 0, 0, ""), false)))
                .as("expired").contains(listId, lineId, "|297=7|");
        assertThat(fix(poller.buildQuoteStatus(line(RfqEvent.RFQ_ENDED, DEALER, 6, line, 2, 0, 0,
                "Venue restarted"), false))).as("a restart").contains(listId, lineId, "|297=6|");
        assertThat(fix(poller.buildStatusReport(line(RfqEvent.STATUS_REPORT, DEALER, 0, line, 2, 0, 0, ""))))
                .as("a status answer").contains(listId, lineId);
        assertThat(fix(poller.buildQuoteStatus(line(RfqEvent.RFQ_ENDED, REQUESTER, 7, line, 2, 0, 0, ""),
                false))).as("the requester keeps its own id").contains("|131=LIST-QR|", lineId);
    }

    @Test
    @DisplayName("a dealer is told about a per line list's line under the line's id")
    void aDealerIsToldAboutAPerLineListsLineUnderTheLinesId() {
        RfqIds.RfqList list = list(false, 2);
        long line = list.lineRfqId(0);

        assertThat(fix(poller.buildQuoteStatus(line(RfqEvent.RFQ_ENDED, DEALER, 7, line, 1, 0, 0, ""), false)))
                .contains("|131=R" + line + "|", "|117=R" + line + "|");
    }

    private RfqIds.RfqList list(final boolean wholeList, final int lines) {
        return list(wholeList, lines, "LIST-QR");
    }

    private RfqIds.RfqList list(final boolean wholeList, final int lines, final String quoteReqId) {
        int[] instruments = new int[lines];
        for (int i = 0; i < lines; i++) {
            instruments[i] = i + 1;
        }
        long listId = seed.openList(REQUESTER, quoteReqId, wholeList, instruments);
        RfqIds.RfqList list = ids.list(listId);
        assertThat(list).isNotNull();
        assertThat(list.lineCount()).isEqualTo(lines);
        assertThat(list.wholeListInvitation()).isEqualTo(wholeList);
        return list;
    }

    private static RfqEvent line(final int type, final int target, final int status, final long rfqId,
            final int instrumentId, final int index, final int size, final String text) {
        return new RfqEvent() {
            @Override public int eventType()       { return type; }
            @Override public int targetSessionId() { return target; }
            @Override public int participantId()   { return target; }
            @Override public int status()          { return status; }
            @Override public long rfqId()          { return rfqId; }
            @Override public long quoteId()        { return 0L; }
            @Override public int instrumentId()    { return instrumentId; }
            @Override public int side()            { return 0; }
            @Override public long price()          { return 0L; }
            @Override public long quantity()       { return 100L; }
            @Override public long expireTimeMs()   { return 1_000L; }
            @Override public int quoteType()       { return 1; }
            @Override public String text()         { return text; }
            @Override public int groupIndex()      { return index; }
            @Override public int groupSize()       { return size; }
        };
    }

    private static Session mockSession(final String remote) {
        Session s = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn(remote);
        when(s.compositeKey()).thenReturn(key);
        when(s.trySend(any(Encoder.class))).thenReturn(100L);
        return s;
    }

    private static String sentOnce(final Session session) {
        ArgumentCaptor<Encoder> sent = ArgumentCaptor.forClass(Encoder.class);
        verify(session, times(1)).trySend(sent.capture());
        List<Encoder> all = sent.getAllValues();
        return fix(all.get(0));
    }

    private static String fix(final Encoder enc) {
        return "|" + ArtioOutboundTestSupport.encode(enc).toString().replace('\u0001', '|');
    }
}
