/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0312 (RQ-12, Feature 011 design "Two-way requests and size disclosure"): what the RFQ response poller
/// writes for a size hidden from dealers, for sizes a dealer did not state, and for the side a two-way
/// request traded or a counter trades.
@Tag("unit")
class ArtioRfqResponsePollerTwoWayTest {

    private static final long PRICE = 100_000_000_000L;
    private static final long OFFER = 101_000_000_000L;

    /// An event of `type` to `target`, with the fields a test sets.
    private static final class Event implements RfqEvent {
        int type;
        int target = 7;
        int status;
        long rfqId;
        long quoteId;
        int side;
        long price;
        long quantity;
        long offerPrice;
        long bidSize;
        long offerSize;
        long counterPrice;
        int version;
        int groupIndex;
        int groupSize;

        @Override public int eventType()       { return type; }
        @Override public int targetSessionId() { return target; }
        @Override public int status()          { return status; }
        @Override public long rfqId()          { return rfqId; }
        @Override public long quoteId()        { return quoteId; }
        @Override public int instrumentId()    { return 1; }
        @Override public int side()            { return side; }
        @Override public long price()          { return price; }
        @Override public long quantity()       { return quantity; }
        @Override public long offerPrice()     { return offerPrice; }
        @Override public long bidSize()        { return bidSize; }
        @Override public long offerSize()      { return offerSize; }
        @Override public long expireTimeMs()   { return 1_000L; }
        @Override public int quoteType()       { return 1; }
        @Override public long counterPrice()   { return counterPrice; }
        @Override public int schemaVersion()   { return version; }
        @Override public int groupIndex()      { return groupIndex; }
        @Override public int groupSize()       { return groupSize; }
    }

    private final RfqIds ids = new RfqIds(4);
    private final RfqIdsSeed seed = new RfqIdsSeed(ids);
    private final ArtioRfqResponsePoller poller = poller();

    private ArtioRfqResponsePoller poller() {
        ArtioRfqResponsePoller p = new ArtioRfqResponsePoller(new QueueRfqEventReader(), Map.of(),
                new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        p.setRfqIds(ids);
        return p;
    }

    private static String fix(final Encoder enc) {
        return "|" + ArtioOutboundTestSupport.encode(enc).toString().replace('\u0001', '|');
    }

    private static Event invitation(final long rfqId, final int status) {
        Event e = new Event();
        e.type = RfqEvent.INVITATION;
        e.rfqId = rfqId;
        e.side = 2;
        e.quantity = 50L;
        e.status = status;
        return e;
    }

    @Test
    @DisplayName("an invitation hiding the size has no OrderQty, and one showing it has")
    void anInvitationHidingTheSizeHasNoOrderQty() {
        long rfqId = seed.openRfq(42, "MY-QR", 1);

        String hidden = fix(poller.buildInvitation(invitation(rfqId, RfqEvent.INVITATION_SIZE_HIDDEN)));
        String shown = fix(poller.buildInvitation(invitation(rfqId, 0)));

        assertThat(hidden).contains("|35=R|", "|131=R" + rfqId + "|", "|55=1|").doesNotContain("|38=", "|54=");
        assertThat(shown).contains("|38=50|").doesNotContain("|54=");
    }

    @Test
    @DisplayName("a whole-list invitation leaves OrderQty out of the lines hiding the size only")
    void aWholeListInvitationLeavesOrderQtyOutOfTheLinesHidingTheSize() {
        long hiddenLine = seed.openRfq(42, "L-1", 1);
        long shownLine = seed.openRfq(42, "L-2", 1);
        Event first = invitation(hiddenLine, RfqEvent.INVITATION_SIZE_HIDDEN);
        first.quantity = 70L;
        first.groupSize = 2;
        Event second = invitation(shownLine, 0);
        second.groupIndex = 1;
        second.groupSize = 2;

        String fix = fix(poller.buildListInvitation(List.of(first, second)));

        assertThat(fix).contains("|146=2|", "|38=50|").doesNotContain("|38=70|");
    }

    @Test
    @DisplayName("a status answer and a quote shown carry the sizes stated, none where none was")
    void aStatusAnswerAndAQuoteShownCarryTheSizesStated() {
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);
        Event unstated = new Event();
        unstated.type = RfqEvent.STATUS_REPORT;
        unstated.rfqId = rfqId;
        unstated.quoteId = quoteId;
        unstated.price = PRICE;
        unstated.offerPrice = OFFER;
        Event stated = new Event();
        stated.type = RfqEvent.STATUS_REPORT;
        stated.rfqId = rfqId;
        stated.quoteId = quoteId;
        stated.price = PRICE;
        stated.offerPrice = OFFER;
        stated.bidSize = 40L;
        stated.offerSize = 40L;
        Event shown = new Event();
        shown.type = RfqEvent.QUOTE_PRESENTED;
        shown.target = 42;
        shown.rfqId = rfqId;
        shown.quoteId = quoteId;
        shown.price = PRICE;
        shown.offerPrice = OFFER;

        assertThat(fix(poller.buildStatusReport(unstated))).contains("|132=100|", "|133=101|")
                .doesNotContain("|134=", "|135=");
        assertThat(fix(poller.buildStatusReport(stated))).contains("|134=40|", "|135=40|");
        assertThat(fix(poller.buildPresentedQuote(shown))).contains("|132=100|", "|133=101|")
                .doesNotContain("|134=", "|135=");
    }

    @Test
    @DisplayName("a dealer's status answer about its countered quote gives the counter's side with its price")
    void aDealersStatusAnswerAboutItsCounteredQuoteGivesTheCountersSide() {
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);
        Event buying = new Event();
        buying.type = RfqEvent.STATUS_REPORT;
        buying.rfqId = rfqId;
        buying.quoteId = quoteId;
        buying.counterPrice = PRICE;
        Event selling = new Event();
        selling.type = RfqEvent.STATUS_REPORT;
        selling.rfqId = rfqId;
        selling.quoteId = quoteId;
        selling.counterPrice = PRICE;
        selling.side = 1;
        Event journaledBefore = new Event();
        journaledBefore.type = RfqEvent.STATUS_REPORT;
        journaledBefore.rfqId = rfqId;
        journaledBefore.quoteId = quoteId;
        journaledBefore.counterPrice = PRICE;
        journaledBefore.version = 14;

        assertThat(fix(poller.buildStatusReport(buying))).contains("|44=100|", "|54=1|");
        assertThat(fix(poller.buildStatusReport(selling))).contains("|44=100|", "|54=2|");
        assertThat(fix(poller.buildStatusReport(journaledBefore))).as("schema 14: its side is no side")
                .contains("|44=100|").doesNotContain("|54=");
    }

    @Test
    @DisplayName("a notice carrying the traded price names the side traded, but not one journaled before")
    void aNoticeCarryingTheTradedPriceNamesTheSideTraded() {
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);
        Event sold = new Event();
        sold.type = RfqEvent.DEALER_NOTICE;
        sold.status = 5;
        sold.rfqId = rfqId;
        sold.quoteId = quoteId;
        sold.price = PRICE;
        sold.side = 1;
        Event noPrice = new Event();
        noPrice.type = RfqEvent.DEALER_NOTICE;
        noPrice.status = 4;
        noPrice.rfqId = rfqId;
        noPrice.quoteId = quoteId;
        Event journaledBefore = new Event();
        journaledBefore.type = RfqEvent.DEALER_NOTICE;
        journaledBefore.status = 5;
        journaledBefore.rfqId = rfqId;
        journaledBefore.quoteId = quoteId;
        journaledBefore.price = PRICE;
        journaledBefore.version = 14;

        assertThat(fix(poller.buildDealerNotice(sold))).contains("|694=5|", "|44=100|", "|54=2|");
        assertThat(fix(poller.buildDealerNotice(noPrice))).contains("|694=4|").doesNotContain("|44=", "|54=");
        assertThat(fix(poller.buildDealerNotice(journaledBefore))).contains("|44=100|").doesNotContain("|54=");
    }

    @Test
    @DisplayName("a two-way counter passed on is one price and its side; one journaled before T-0312 as it was")
    void aTwoWayCounterPassedOnIsOnePriceAndItsSide() {
        long rfqId = seed.openRfq(42, "MY-QR", 1);
        long quoteId = seed.newQuote("DLR", 7, "DLR-Q", rfqId);
        Event buying = new Event();
        buying.type = RfqEvent.DEALER_NOTICE;
        buying.status = 2;
        buying.rfqId = rfqId;
        buying.quoteId = quoteId;
        buying.price = OFFER;
        Event old = new Event();
        old.type = RfqEvent.DEALER_NOTICE;
        old.status = 2;
        old.rfqId = rfqId;
        old.quoteId = quoteId;
        old.side = 2;
        old.price = PRICE;
        old.offerPrice = OFFER;
        old.quantity = 50L;
        old.version = 14;

        assertThat(fix(poller.buildDealerNotice(buying))).contains("|694=2|", "|44=101|", "|54=1|")
                .doesNotContain("|132=", "|133=", "|38=");
        assertThat(fix(poller.buildDealerNotice(old))).contains("|44=100|", "|54=2|", "|132=100|", "|133=101|",
                "|38=50|");
    }
}
