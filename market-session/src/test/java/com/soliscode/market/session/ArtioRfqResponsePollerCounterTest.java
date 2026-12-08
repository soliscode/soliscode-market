/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0357 (Feature 011 design "Counters"): what the RFQ response poller writes for counters: the counter
/// passed on to the dealer (Price, Side, OrderQty; BidPx and OfferPx only on a two-way counter journaled
/// before T-0312, which named no side), the counter's QuoteRespID on a re-quote shown and on the reports
/// about the counter, the dealer's accept's QuoteRespID on its fill, and the counter's price on the dealer's
/// status answer.
@Tag("unit")
class ArtioRfqResponsePollerCounterTest {

    private static final long PX_100 = 100_000_000_000L;
    private static final long PX_102 = 102_000_000_000L;
    private static final int REQUESTER = 42;
    private static final int DEALER = 7;

    private final RfqIds ids = new RfqIds(4);
    private final RfqIdsSeed seed = new RfqIdsSeed(ids);
    private final long rfqId = seed.openRfq(REQUESTER, "MY-QR", 1);
    private final long quoteId = seed.newQuote("DLR", DEALER, "DLR-Q", rfqId);
    private final ArtioRfqResponsePoller poller = poller();

    private ArtioRfqResponsePoller poller() {
        ArtioRfqResponsePoller p = new ArtioRfqResponsePoller(new QueueRfqEventReader(), Map.of(),
                new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        p.setRfqIds(ids);
        return p;
    }

    /// An event with the fields a counter's messages use; everything else 0.
    private record Ev(int eventType, int targetSessionId, int status, long rfqId, long quoteId, int side,
                      long price, long quantity, long offerPrice, int quoteType, String text, long requestRef,
                      long counterPrice) implements RfqEvent {
        @Override public int instrumentId() { return 1; }
    }

    private static String fix(final Encoder enc) {
        return "|" + ArtioOutboundTestSupport.encode(enc).toString().replace('\u0001', '|');
    }

    @Test
    @DisplayName("a two-way counter journaled before T-0312 is passed on as it was, with both prices")
    void aTwoWayCounterJournaledBeforeT0312IsPassedOnAsItWas() {
        String notice = fix(poller.buildDealerNotice(new Ev(RfqEvent.DEALER_NOTICE, DEALER, 2, rfqId, quoteId, 2,
                PX_100, 50L, PX_102, -1, "Counter", 0L, 0L)));

        assertThat(notice).contains("|35=AJ|", "|117=DLR-Q|", "|694=2|", "|44=100|", "|54=2|", "|38=50|",
                "|132=100|", "|133=102|", "|58=Counter|").doesNotContain("|131=");
    }

    @Test
    @DisplayName("a counter on a sell carries Price and Side and no BidPx or OfferPx")
    void aCounterOnASellCarriesPriceAndSideAndNoBidPxOrOfferPx() {
        String notice = fix(poller.buildDealerNotice(new Ev(RfqEvent.DEALER_NOTICE, DEALER, 2, rfqId, quoteId, 1,
                PX_100, 50L, 0L, -1, "Counter", 0L, 0L)));

        assertThat(notice).contains("|694=2|", "|44=100|", "|54=2|", "|38=50|").doesNotContain("|132=", "|133=");
    }

    @Test
    @DisplayName("a re-quote shown and a report about the counter carry the counter's QuoteRespID")
    void aReQuoteShownAndAReportAboutTheCounterCarryTheCountersQuoteRespId() {
        long ref = seed.response("C-1");

        String requote = fix(poller.buildPresentedQuote(new Ev(RfqEvent.QUOTE_PRESENTED, REQUESTER, 0, rfqId,
                quoteId, 0, 0L, 50L, PX_102, 3, "", ref, 0L)));
        String plain = fix(poller.buildPresentedQuote(new Ev(RfqEvent.QUOTE_PRESENTED, REQUESTER, 0, rfqId,
                quoteId, 0, 0L, 50L, PX_102, 1, "", 0L, 0L)));
        String declined = fix(poller.buildQuoteStatus(new Ev(RfqEvent.QUOTE_STATUS, REQUESTER, 0, rfqId, quoteId,
                0, 0L, 0L, 0L, -1, "Counter declined: the quote stands", ref, 0L), true));

        assertThat(requote).contains("|35=S|", "|693=C-1|", "|537=3|", "|133=102|");
        assertThat(plain).doesNotContain("|693=");
        assertThat(declined).contains("|35=AI|", "|693=C-1|", "|297=0|", "|58=Counter declined: the quote stands|");
    }

    @Test
    @DisplayName("the dealer's fill from its accept carries the accept's QuoteRespID")
    void theDealersFillFromItsAcceptCarriesTheAcceptsQuoteRespId() {
        long ref = seed.response("D-1");

        String fill = fix(poller.buildTradeExecuted(new Ev(RfqEvent.TRADE_EXECUTED, DEALER, 0, rfqId, quoteId, 1,
                PX_100, 50L, 0L, -1, "", ref, 0L)));

        assertThat(fill).contains("|35=8|", "|11=DLR-Q|", "|693=D-1|", "|31=100|");
    }

    @Test
    @DisplayName("the dealer's status answer about its countered quote carries the counter's price")
    void theDealersStatusAnswerAboutItsCounteredQuoteCarriesTheCountersPrice() {
        String answer = fix(poller.buildStatusReport(new Ev(RfqEvent.STATUS_REPORT, DEALER, 0, rfqId, quoteId, 0,
                0L, 50L, PX_102, -1, "Counter outstanding", 0L, PX_100)));
        String other = fix(poller.buildStatusReport(new Ev(RfqEvent.STATUS_REPORT, DEALER, 0, rfqId, quoteId, 0,
                0L, 50L, PX_102, -1, "", 0L, 0L)));

        assertThat(answer).contains("|117=DLR-Q|", "|44=100|", "|133=102|", "|58=Counter outstanding|");
        assertThat(other).doesNotContain("|44=");
    }
}
