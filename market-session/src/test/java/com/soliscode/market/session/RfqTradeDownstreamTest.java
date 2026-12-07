/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0307 (Feature 011 RQ-7, ADR 049): the RFQ response poller pairs a trade's two legs for the
/// downstream consumers, keeps its reported position before a leg whose partner it has not read,
/// passes each leg and end-of-day cut on, sends no cut, and states the trade's own time and account
/// on its ExecutionReports; the session layer's downstream copies the trade to drop copy, volume,
/// positions and the RFQ last price.
@Tag("unit")
class RfqTradeDownstreamTest {

    private static final long TRADE = (15L << 59) | (3L << 20) | 1;
    private static final long TIME = 1_762_200_000_123L;

    private static RfqEvent leg(final int target, final int side, final int account, final long tradeId) {
        return leg(target, side, account, tradeId, 0);
    }

    private static RfqEvent leg(final int target, final int side, final int account, final long tradeId,
            final int counterparty) {
        return new RfqEvent() {
            @Override public int eventType()       { return RfqEvent.TRADE_EXECUTED; }
            @Override public int targetSessionId() { return target; }
            @Override public int status()          { return 0; }
            @Override public long rfqId()          { return 4L; }
            @Override public long quoteId()        { return 9L; }
            @Override public int instrumentId()    { return 1; }
            @Override public int side()            { return side; }
            @Override public long price()          { return 100_000_000_000L; }
            @Override public long quantity()       { return 50L; }
            @Override public long tradeId()        { return tradeId; }
            @Override public int accountId()       { return account; }
            @Override public long transactTimeMs() { return TIME; }
            @Override public int counterpartyId()  { return counterparty; }
        };
    }

    private static RfqEvent cut() {
        return new RfqEvent() {
            @Override public int eventType()       { return RfqEvent.EOD_CUT; }
            @Override public int targetSessionId() { return 0; }
            @Override public int status()          { return 0; }
            @Override public long rfqId()          { return 0L; }
            @Override public long quoteId()        { return 0L; }
            @Override public int instrumentId()    { return 0; }
            @Override public int side()            { return 0; }
            @Override public long price()          { return 20_251_103L; }
            @Override public long quantity()       { return 0L; }
        };
    }

    private static final class Recording implements RfqTradeListener {
        final List<RfqEvent> journaled = new ArrayList<>();
        final List<RfqTrade> trades = new ArrayList<>();

        @Override
        public void onJournaled(final RfqEvent event, final long position) {
            journaled.add(event);
        }

        @Override
        public void onTrade(final RfqTrade trade) {
            trades.add(trade);
        }
    }

    @Test
    @DisplayName("a trades two legs are paired requester first and a cut is passed on not sent")
    void aTradesTwoLegsArePairedRequesterFirstAndACutIsPassedOnNotSent() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, new HashMap<>(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        Recording listener = new Recording();
        poller.addTradeListener(listener);
        queue.offer(leg(42, 0, 5, TRADE));
        queue.offer(leg(0x10000001, 1, 6, TRADE));
        queue.offer(cut());

        poller.drainAll();

        assertThat(listener.journaled).extracting(RfqEvent::eventType)
                .containsExactly(RfqEvent.TRADE_EXECUTED, RfqEvent.TRADE_EXECUTED, RfqEvent.EOD_CUT);
        assertThat(listener.trades).singleElement().satisfies(t -> {
            assertThat(t.requesterLeg().targetSessionId()).isEqualTo(42);
            assertThat(t.dealerLeg().targetSessionId()).isEqualTo(0x10000001);
            assertThat(t.requesterOrderId()).isEqualTo("R4-1");
            assertThat(t.dealerOrderId()).isEqualTo("R4-2");
        });
    }

    private static Map<Integer, Session> sessions() {
        Map<Integer, Session> sessions = new HashMap<>();
        for (final int id : new int[] {42, 0x10000001}) {
            Session s = mock(Session.class);
            CompositeKey key = mock(CompositeKey.class);
            when(key.localCompId()).thenReturn("MARKET");
            when(key.remoteCompId()).thenReturn("C" + id);
            when(s.compositeKey()).thenReturn(key);
            when(s.trySend(any(Encoder.class))).thenReturn(100L);
            sessions.put(id, s);
        }
        return sessions;
    }

    @Test
    @DisplayName("the reported position stays before a leg whose partner is unread")
    void theReportedPositionStaysBeforeALegWhosePartnerIsUnread() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessions(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.addTradeListener(new Recording());
        queue.offer(cut());
        queue.offer(leg(42, 0, 5, TRADE));

        poller.drainAll();
        assertThat(poller.reported()).as("before the first leg").isEqualTo(1L);

        queue.offer(leg(0x10000001, 1, 6, TRADE));
        poller.drainAll();
        assertThat(poller.reported()).isEqualTo(3L);
    }

    @Test
    @DisplayName("a leg without its partner is not copied")
    void aLegWithoutItsPartnerIsNotCopied() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessions(), new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        Recording listener = new Recording();
        poller.addTradeListener(listener);
        queue.offer(leg(42, 0, 5, TRADE));
        queue.offer(cut());

        poller.drainAll();

        assertThat(listener.trades).isEmpty();
        assertThat(poller.reported()).isEqualTo(2L);
    }

    @Test
    @DisplayName("a trades report states its own time and account")
    void aTradesReportStatesItsOwnTimeAndAccount() {
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(new QueueRfqEventReader(), new HashMap<>(),
                new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setAccountNames(id -> id == 5 ? "ACC5" : null);

        String report = "|" + ArtioOutboundTestSupport.encode(poller.buildTradeExecuted(leg(42, 0, 5, TRADE)))
                .toString().replace('\u0001', '|');

        assertThat(report).contains("|60=20251103-20:00:00.123|", "|1=ACC5|", "|527=" + TRADE + "|");
    }

    @Test
    @DisplayName("the downstream copies the trade to drop copy volume positions and the rfq last price")
    void theDownstreamCopiesTheTradeToDropCopyVolumePositionsAndTheRfqLastPrice() {
        PositionStore positions = new PositionStore();
        DailyVolumeStore volumes = new DailyVolumeStore();
        PositionFillHandler fills = new PositionFillHandler(positions, volumes, new OrderContextStore());
        LastTradePriceCache lastPrices = new LastTradePriceCache(4);
        DropCopyService dropCopy = mock(DropCopyService.class);
        RfqTradeDownstream downstream = new RfqTradeDownstream(fills, lastPrices, dropCopy,
                compId -> "REQ".equals(compId) ? 7 : 8, id -> "ACC" + id, id -> "UST10Y", () -> 0L);

        downstream.onTrade(new RfqTradeListener.RfqTrade(leg(42, 0, 5, TRADE), leg(0x10000001, 1, 6, TRADE),
                "R4-1", "HIT-1", "R4-2", "Q-1", "REQ", "DLR"));

        assertThat(volumes.getOrCreate(5, 1).dailyCumQty()).isEqualTo(50L);
        assertThat(volumes.getOrCreate(6, 1).dailyCumQty()).isEqualTo(50L);
        assertThat(positions.getOrCreate(5, 1).longQty()).isEqualTo(50L);
        assertThat(positions.getOrCreate(6, 1).shortQty()).isEqualTo(50L);
        assertThat(lastPrices.get(1).rfqLastPx()).isEqualTo(100_000_000_000L);
        assertThat(lastPrices.getForStopTrigger(1)).as("stop triggers never read the RFQ slot").isZero();
        ArgumentCaptor<DropCopyTradeRecord> copied = ArgumentCaptor.forClass(
                DropCopyTradeRecord.class);
        verify(dropCopy).onRfqTrade(copied.capture(), eq(1));
        DropCopyTradeRecord record = copied.getValue();
        assertThat(record.mechanism()).isEqualTo(DropCopyTradeRecord.RFQ);
        assertThat(record.matchId()).isEqualTo(TRADE);
        assertThat(record.secondaryExecId()).isEqualTo(TRADE);
        assertThat(record.transactTimeMs()).isEqualTo(TIME);
        assertThat(record.aggressorSide().orderIdText()).isEqualTo("R4-1");
        assertThat(record.aggressorSide().account()).isEqualTo("ACC5");
        assertThat(record.passiveSide().clOrdId()).isEqualTo("Q-1");
    }

    /// T-0313 (RQ-13): the copy is anonymous when the requester's leg names no one, and names both
    /// sides when it names the dealer.
    @Test
    @DisplayName("a trade whose requester leg names no one is copied anonymously")
    void aTradeWhoseRequesterLegNamesNoOneIsCopiedAnonymously() {
        RfqTradeDownstream downstream = new RfqTradeDownstream(
                new PositionFillHandler(new PositionStore(), new DailyVolumeStore(), new OrderContextStore()),
                new LastTradePriceCache(4), null, compId -> 0, id -> null, id -> "UST10Y", () -> 0L);

        DropCopyTradeRecord anonymous = downstream.record(new RfqTradeListener.RfqTrade(leg(42, 0, 5, TRADE),
                leg(0x10000001, 1, 6, TRADE), "R4-1", "HIT-1", "R4-2", "Q-1", "REQ", "DLR"));
        DropCopyTradeRecord named = downstream.record(new RfqTradeListener.RfqTrade(leg(42, 0, 5, TRADE, 2),
                leg(0x10000001, 1, 6, TRADE, 1), "R4-1", "HIT-1", "R4-2", "Q-1", "REQ", "DLR"));

        assertThat(anonymous.anonymous()).isTrue();
        assertThat(named.anonymous()).isFalse();
    }
}
