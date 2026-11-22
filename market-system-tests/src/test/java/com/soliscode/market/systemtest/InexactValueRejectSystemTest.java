/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteCancelBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0288: over the FIX wire, a price the venue cannot hold exactly is refused with the reason,
/// never truncated. The venue holds 9 decimals (T-0290, ADR 046); 99.5156250001 has 10. Before
/// T-0288 the extra decimals were dropped and the order accepted.
///
/// Runs against the shared `topology-a` context.
@Tag("system")
class InexactValueRejectSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Test
    @DisplayName("an order at a price with more decimals than the venue holds is rejected with the reason")
    void anOrderAtAPriceWithMoreDecimalsThanTheVenueHoldsIsRejectedWithTheReason() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 12);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("99.5156250001").build(), clOrdId);

        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report.getString(FixTags.ORD_STATUS)).isEqualTo("8");
        assertThat(report.getString(FixTags.TEXT))
                .isEqualTo("Price 99.5156250001 has more decimals than the venue's 9");
        assertThat(report.getInt(FixTags.ORD_REJ_REASON)).isZero();
    }

    @Test
    @DisplayName("a fractional quantity is rejected with the reason")
    void aFractionalQuantityIsRejectedWithTheReason() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 12);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100.5").price("99.5").build(), clOrdId);

        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report.getString(FixTags.ORD_STATUS)).isEqualTo("8");
        assertThat(report.getString(FixTags.TEXT)).isEqualTo("OrderQty 100.5 is not a whole number");
    }

    @Test
    @DisplayName("a quote at a price with more decimals than the venue holds is refused with a rejecting status report")
    void aQuoteAtAPriceWithMoreDecimalsThanTheVenueHoldsIsRefusedWithARejectingStatusReport() {
        ArtioFixTestClient dealer = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        dealer.clearCaptured();
        String requestId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(requestId).symbol("MSFT").side('1').orderQty(100).build());
        String quoteReqId = "";
        try {
            FixView invitation = dealer.awaitMessage("R", TIMEOUT);
            quoteReqId = invitation.getString(FixTags.QUOTE_REQ_ID);
            dealer.clearCaptured();

            dealer.send(ArtioQuoteBuilder.create()
                    .quoteReqId(quoteReqId).quoteId("28801").symbol("MSFT")
                    .bidPx("10.1234567891").offerPx("11").orderQty(100)
                    .build());

            FixView refusal = statusReport(dealer, "28801");
            assertThat(refusal).as("a QuoteStatusReport for QuoteID 28801").isNotNull();
            assertThat(refusal.getInt(FixTags.QUOTE_STATUS)).as("Rejected").isEqualTo(5);
            assertThat(refusal.getString(FixTags.TEXT))
                    .isEqualTo("BidPx 10.1234567891 has more decimals than the venue's 9");
            assertThat(refusal.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(quoteReqId);
        } finally {
            // The refused quote leaves the RFQ open until it is cancelled or its window expires. Cancel
            // it and wait for the dealer's notice of its end, so that a late notice cannot be read as
            // the next RFQ test's invitation.
            artioOrderEntryClient.send(ArtioQuoteCancelBuilder.create().quoteReqId(requestId).build());
            awaitEndNotice(dealer, quoteReqId);
            dealer.clearCaptured();
        }
    }

    /// Waits, without failing, for the dealer's report that the RFQ ended (cancelled or expired): a
    /// QuoteStatusReport for it that is not about the refused quote.
    private static void awaitEndNotice(final ArtioFixTestClient dealer, final String quoteReqId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!quoteReqId.isEmpty() && System.nanoTime() < deadline) {
            for (final FixView m : dealer.capturedMessages()) {
                if ("AI".equals(m.msgType()) && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                        && !(m.isSetField(FixTags.QUOTE_ID) && "28801".equals(m.getString(FixTags.QUOTE_ID)))) {
                    return;
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
    }

    /// The dealer's QuoteStatusReport naming the quote, or `null` if none arrives in time.
    private static @Nullable FixView statusReport(final ArtioFixTestClient dealer, final String quoteId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : dealer.capturedMessages()) {
                if ("AI".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_ID)
                        && quoteId.equals(m.getString(FixTags.QUOTE_ID))) {
                    return m;
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        return null;
    }
}
