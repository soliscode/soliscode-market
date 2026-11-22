/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.Set;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0304 (RQ-4) over the FIX wire: the RFQ engine follows settings other than their defaults
/// (profile `topology-a-rfq-settings`): quoting closes after 1 s, a dealer may not revise its
/// quote, negotiation is off, quantities are matched MINIMUM. An RFQ's dealers are its group's,
/// changed at runtime for the next RFQ, or, where no list is named, every dealer logged on but
/// the requester (`market.rfq.no-dealer-list: EVERYONE`, the default), a dealer logging on later
/// included (T-0352).
///
/// ARTIOCLIENT1 requests; ARTIOCLIENT2 and ARTIOCLIENT3 may quote (RFQ role BOTH, the default).
@Tag("system")
class RfqSettingsSystemTest extends RfqVenueSupport {

    private static final String GROUP_ONLY = "RFQSET";
    private static final String NO_LIST = "RFQEVERY";

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-settings");
        logOnClients();
    }

    @AfterAll
    static void stopTheVenue() {
        stopVenue();
    }

    @BeforeEach
    void clearCaptured() {
        freshClients();
    }

    private static QuoteEncoder quoteOf(final String venueRfq, final String symbol, final String quoteId,
                                        final long size) {
        return ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(quoteId).symbol(symbol)
                .bidPx("1").offerPx("101").orderQty(size).quoteType(1).build();
    }

    // --- quote-window.timer-seconds: 1 ---

    @Test
    @DisplayName("quoting closes after the configured window")
    void quotingClosesAfterTheConfiguredWindow() {
        String quoteReqId = id("WIN");
        long sent = System.nanoTime();
        open(quoteReqId, GROUP_ONLY, null);

        FixView ended = requester.awaitQuoteStatus(quoteReqId, "7", TIMEOUT);
        assertThat(ended.getString(FixTags.TEXT)).isEqualTo("No tradeable quotes received");
        // The default window is 30 s, topology-a's 2 s; this one is 1 s.
        assertThat((System.nanoTime() - sent) / 1_000_000L).isLessThan(1_900L);
    }

    // --- allow-dealer-quote-update: false ---

    @Test
    @DisplayName("a dealers second quote is refused when revisions are off")
    void aDealersSecondQuoteIsRefusedWhenRevisionsAreOff() {
        String quoteReqId = id("UPD");
        String venueRfq = open(quoteReqId, GROUP_ONLY, null);
        dealer.send(quoteOf(venueRfq, GROUP_ONLY, id("Q"), 100));
        String second = id("Q");
        dealer.send(quoteOf(venueRfq, GROUP_ONLY, second, 100));

        FixView refused = awaitWith(dealer, "AI", FixTags.QUOTE_ID, second);
        assertThat(refused.getString(FixTags.QUOTE_STATUS)).isEqualTo("5");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Duplicate quote; updates not allowed");
    }

    // --- allow-negotiation: false (the default) ---

    @Test
    @DisplayName("a counter is refused when negotiation is off")
    void aCounterIsRefusedWhenNegotiationIsOff() {
        String quoteReqId = id("NEG");
        String venueRfq = open(quoteReqId, GROUP_ONLY, null);
        dealer.send(quoteOf(venueRfq, GROUP_ONLY, id("Q"), 100));
        String venueQuote = awaitWith(requester, "S", FixTags.QUOTE_ID, null).getString(FixTags.QUOTE_ID);

        String counterId = id("CTR");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(counterId).quoteReqId(quoteReqId)
                .quoteId(venueQuote).quoteRespType(2).build());

        // T-0357 (Rule NEG-0): a BusinessMessageReject, BusinessRejectReason 0, echoing the QuoteRespID.
        FixView refused = awaitWith(requester, "j", 379, counterId);
        assertThat(refused.getString(380)).isEqualTo("0");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Negotiation is not enabled for this venue");
        assertThat(dealer.capturedMessages()).noneMatch(m -> "AJ".equals(m.msgType()));
    }

    // --- quantity-matching: MINIMUM ---

    @Test
    @DisplayName("an over quote is taken and trades the requested quantity")
    void anOverQuoteIsTakenAndTradesTheRequestedQuantity() {
        String quoteReqId = id("MIN");
        String venueRfq = open(quoteReqId, GROUP_ONLY, null);
        dealer.send(quoteOf(venueRfq, GROUP_ONLY, id("Q"), 150));
        String venueQuote = awaitWith(requester, "S", FixTags.QUOTE_ID, null).getString(FixTags.QUOTE_ID);

        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(venueQuote).quoteRespType(1).build());

        FixView fill = awaitWith(requester, "8", FixTags.CL_ORD_ID, respId);
        assertThat(fill.getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(fill.getString(FixTags.LAST_QTY)).isEqualTo("100");
    }

    // --- the dealer list ---

    @Test
    @DisplayName("the groups dealer list changed at runtime takes effect for the next rfq")
    void theGroupsDealerListChangedAtRuntimeTakesEffectForTheNextRfq() throws Exception {
        open(id("GRP"), GROUP_ONLY, null);
        settle();
        assertThat(invitationsOn(otherDealer(), GROUP_ONLY)).isZero();

        setGroupDealers(Set.of("ARTIOCLIENT3"));
        try {
            freshClients();
            requester.send(request(id("GRP"), GROUP_ONLY, null));
            venueRfq(otherDealer(), GROUP_ONLY);
            settle();
            assertThat(invitationsOn(dealer, GROUP_ONLY)).isZero();
        } finally {
            setGroupDealers(Set.of("ARTIOCLIENT2"));
        }
    }

    @Test
    @DisplayName("an instrument naming no list is quoted by every dealer logged on but not the requester")
    void anInstrumentNamingNoListIsQuotedByEveryDealerLoggedOnButNotTheRequester() {
        requester.send(request(id("ALL"), NO_LIST, null));

        venueRfq(dealer, NO_LIST);
        venueRfq(otherDealer(), NO_LIST);
        settle();
        assertThat(invitationsOn(requester, NO_LIST)).isZero();
    }

    /// T-0352: a dealer that logs on after RFQs have opened (a firm session, `market.firms[*].sessions`,
    /// with RFQ role DEALER) is invited to the RFQs opened after its logon, on an instrument that
    /// names no dealer list, and the dealers logged on before it still are.
    @Test
    @DisplayName("a dealer logging on later is invited to the next rfq on an instrument naming no list")
    void aDealerLoggingOnLaterIsInvitedToTheNextRfqOnAnInstrumentNamingNoList() {
        requester.send(request(id("PRE"), NO_LIST, null));
        venueRfq(dealer, NO_LIST);

        ArtioFixTestClient late = client("ARTIOCLIENT2B");
        try {
            requester.send(request(id("LATE"), NO_LIST, null));
            // ARTIOCLIENT2B was not logged on for PRE, so its only invitation is LATE's.
            String lateRfq = venueRfq(late, NO_LIST);
            awaitWith(dealer, "R", FixTags.QUOTE_REQ_ID, lateRfq);
            awaitWith(otherDealer(), "R", FixTags.QUOTE_REQ_ID, lateRfq);
        } finally {
            late.stop();
        }
    }

    private static void setGroupDealers(final Set<String> dealers) throws Exception {
        venue.getBean(InstrumentGroupService.class).updateGroup("RFQSETGRP", new GroupUpdate(
                null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(dealers),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep()), Principal.SYSTEM, "T-0304").get();
    }

    private static long invitationsOn(final ArtioFixTestClient c, final String symbol) {
        return c.capturedMessages().stream()
                .filter(m -> "R".equals(m.msgType()) && symbol.equals(m.getString(FixTags.SYMBOL))).count();
    }

    /// Gives an invitation that should not come the time it would take to arrive.
    private static void settle() {
        LockSupport.parkNanos(500_000_000L);
    }
}
