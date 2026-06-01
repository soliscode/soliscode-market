package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.MinDealerTopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RFQ-12: Min-dealer quote-window (W-2).
///
/// T-0131 / T-0136 — fully Artio-native.
class RfqMinDealerWindowSystemTest extends MinDealerTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    @Test
    void rfq_minDealerWindowStrategy_picksBestSubset() throws Exception {
        ArtioFixTestClient dealer1 = additionalArtioOrderEntryClient("ARTIOMINCLIENT2");
        ArtioFixTestClient dealer2 = additionalArtioOrderEntryClient("ARTIOMINCLIENT3");
        artioOrderEntryClient.clearCaptured();

        String quoteReqId = uniqueId();

        long start = System.currentTimeMillis();
        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100)
                .build());

        FixView broadcast1 = dealer1.awaitMessage("AI", LONG_TIMEOUT);
        FixView broadcast2 = dealer2.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast1).isNotNull();
        assertThat(broadcast2).isNotNull();

        dealer1.clearCaptured();
        dealer2.clearCaptured();

        // Dealer 1 quotes TRADEABLE
        dealer1.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast1.getString(FixTags.QUOTE_REQ_ID))
                .quoteId("7301").symbol("MSFT")
                .bidPx("10.00").offerPx("10.05").orderQty(100)
                .quoteType(1)
                .build());
        assertThat(dealer1.awaitMessage("AI", TIMEOUT)).isNotNull();

        // Dealer 2 quotes TRADEABLE — second tradeable closes the window under
        // MIN_DEALER=2, well before the 10s timer outer bound.
        dealer2.clearCaptured();
        dealer2.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast2.getString(FixTags.QUOTE_REQ_ID))
                .quoteId("7302").symbol("MSFT")
                .bidPx("10.01").offerPx("10.03").orderQty(100)
                .quoteType(1)
                .build());
        assertThat(dealer2.awaitMessage("AI", TIMEOUT)).isNotNull();

        // Requester HIT_LIFT on dealer 2's better quote (ask 10.03)
        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create()
                .quoteReqId(quoteReqId).quoteId("7302").quoteRespType(1)
                .build());

        FixView fill = artioOrderEntryClient.awaitMessage("8", LONG_TIMEOUT);
        assertThat(fill).isNotNull();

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
