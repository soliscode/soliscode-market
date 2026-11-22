/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code RfqMinDealerWindowSystemTest} (AC-RFQ-12).
///
/// Activates the {@code topology-c-min-dealer} overlay which configures
/// {@code quote-window.default-type=MIN_DEALER}, {@code min-dealers=2},
/// {@code timer-seconds=10}. Verifies the RFQ closes when the second
/// TRADEABLE quote arrives — well before the 10s outer timer.
///
/// T-0131 / T-0136 — fully Artio-native. RFQ messages built via the new
/// `ArtioQuoteRequestBuilder` / `ArtioQuoteBuilder` /
/// `ArtioQuoteResponseBuilder`. The venue's dictionary keeps an optional
/// `QuoteReqID (131)` on `QuoteResponse` for clients that send it; FIX 4.4
/// has none there, and the venue finds the RFQ from the QuoteID (T-0351).
@Tag("system")
class TopologyCRfqMinDealerWindowSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    /// T-0301: a dealer may not reuse a QuoteID (one id space per session), so each test instance,
    /// and each rerun, quotes with ids of its own.
    private final String q7301 = "7301-" + UUID.randomUUID().toString().substring(0, 8);
    private final String q7302 = "7302-" + UUID.randomUUID().toString().substring(0, 8);

    private ArtioFixTestClient dealer1;
    private ArtioFixTestClient dealer2;

    @Override
    protected String[] extraPrimaryProfiles() {
        return new String[]{"topology-c-min-dealer"};
    }

    @AfterEach
    void cleanup() {
        // Cached clients managed by the harness — don't call stop().
        dealer1 = null;
        dealer2 = null;
    }

    @Test
    @DisplayName("rfq min dealer window strategy picks best subset")
    void rfqMinDealerWindowStrategyPicksBestSubset() throws Exception {
        dealer1 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        dealer2 = additionalArtioOrderEntryClient("ARTIOCCLIENT3");
        artioOrderEntryClient.clearCaptured();

        String quoteReqId = uniqueId();

        long start = System.currentTimeMillis();
        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100)
                .build());

        FixView broadcast1 = dealer1.awaitMessage("R", LONG_TIMEOUT);
        FixView broadcast2 = dealer2.awaitMessage("R", LONG_TIMEOUT);
        assertThat(broadcast1).isNotNull();
        assertThat(broadcast2).isNotNull();

        dealer1.clearCaptured();
        dealer2.clearCaptured();

        dealer1.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast1.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(q7301).symbol("MSFT")
                .bidPx("10").offerPx("15").orderQty(100)
                .quoteType(1)
                .build());
        assertThat(dealer1.awaitMessage("AI", TIMEOUT)).isNotNull();

        dealer2.clearCaptured();
        dealer2.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast2.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(q7302).symbol("MSFT")
                .bidPx("11").offerPx("13").orderQty(100)
                .quoteType(1)
                .build());
        assertThat(dealer2.awaitMessage("AI", TIMEOUT).getString(297)).isEqualTo("0");

        // T-0305: the second tradeable quote closed quoting (W-2): a revision is now refused.
        String revision = "7303-" + UUID.randomUUID().toString().substring(0, 8);
        dealer1.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast1.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(revision).symbol("MSFT")
                .bidPx("10").offerPx("12").orderQty(100)
                .quoteType(1)
                .build());
        long revisionDeadline = System.nanoTime() + TIMEOUT.toNanos();
        FixView refusedRevision = null;
        while (refusedRevision == null && System.nanoTime() < revisionDeadline) {
            for (final FixView m : dealer1.capturedMessages()) {
                if ("AI".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_ID)
                        && revision.equals(m.getString(FixTags.QUOTE_ID))) {
                    refusedRevision = m;
                }
            }
            java.util.concurrent.locks.LockSupport.parkNanos(20_000_000L);
        }
        assertThat(refusedRevision).as("the revision is answered").isNotNull();
        assertThat(refusedRevision.getString(297)).isEqualTo("5");
        assertThat(refusedRevision.getString(FixTags.TEXT)).isEqualTo("Quote window has closed");

        String hitId = "HIT-" + UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create()
                .quoteReqId(quoteReqId).quoteRespId(hitId)
                .quoteId(artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, "13", LONG_TIMEOUT)).quoteRespType(1)
                .build());

        FixView fill = RfqScenarios.awaitWith(artioOrderEntryClient, "8", FixTags.CL_ORD_ID, hitId, LONG_TIMEOUT);
        assertThat(fill).isNotNull();
        assertThat(fill.getString(FixTags.LAST_PX)).as("the best of the two quotes").isEqualTo("13");

        long elapsed = System.currentTimeMillis() - start;
        assertThat(elapsed)
                .as("MIN_DEALER=2 window should close on 2nd tradeable quote, "
                        + "well before the 10s timer outer bound")
                .isLessThan(9_000);
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
