package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0303 (RQ-3, Feature 011 Rule TE-2) over the FIX wire: AUTO_BEST, on a venue of its own
/// (profiles `topology-a-rfq-lifecycle` and `topology-a-rfq-auto-best`; quoting closes after 2 s).
@Tag("system")
class RfqAutoBestSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String VENUE = "MARKET";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    private static ConfigurableApplicationContext venue;
    private static int oePort;
    private static String aeronDirectory;
    private static ArtioFixTestClient requester;
    private static ArtioFixTestClient dealer;
    private static ArtioFixTestClient otherDealer;

    @BeforeAll
    static void startTheVenue() throws Exception {
        oePort = SharedPortAllocator.allocate();
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a", "topology-a-rfq-lifecycle", "topology-a-rfq-auto-best")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("rfq-auto-best-dc-"),
                        "--market.transport.type=IN_PROCESS",
                        "--market.persistence.enabled=false",
                        "--market.metrics.enabled=false");
        venue.getBean(MarketStateManager.class).open();
        aeronDirectory = venue.getBean(MediaDriver.class).aeronDirectoryName();
        requester = client("ARTIOCLIENT1");
        dealer = client("ARTIOCLIENT2");
        otherDealer = client("ARTIOCLIENT3");
    }

    @AfterAll
    static void stopTheVenue() {
        for (ArtioFixTestClient client : new ArtioFixTestClient[] {requester, dealer, otherDealer}) {
            if (client != null) {
                client.stop();
            }
        }
        if (venue != null) {
            venue.close();
        }
    }

    /// Feature 011 Rule TE-2: when quoting closes on the timer the venue executes against the best
    /// quote. Both sides get their fills, the other dealer is told it was done away, and the
    /// requester, which may not accept a quote itself, is shown none.
    @Test
    void theVenueExecutesAgainstTheBestQuote_whenQuotingCloses() {
        String quoteReqId = "AB" + UUID.randomUUID().toString().substring(0, 8);
        requester.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol("RFQLIVE")
                .side('1').orderQty(100).build());
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        String venueRfq = dealer.awaitMessage("R", TIMEOUT).getString(FixTags.QUOTE_REQ_ID);
        otherDealer.awaitMessage("R", TIMEOUT);

        String worse = "W" + UUID.randomUUID().toString().substring(0, 8);
        String best = "B" + UUID.randomUUID().toString().substring(0, 8);
        dealer.send(ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(worse).symbol("RFQLIVE")
                .bidPx("1").offerPx("12").orderQty(100).quoteType(1).build());
        otherDealer.send(ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(best).symbol("RFQLIVE")
                .bidPx("1").offerPx("11").orderQty(100).quoteType(1).build());

        FixView fill = requester.awaitMessage("8", TIMEOUT);
        assertThat(fill.getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(fill.getString(FixTags.LAST_PX)).isEqualTo("11");
        assertThat(fill.getString(FixTags.CL_ORD_ID)).as("the requester's QuoteReqID").isEqualTo(quoteReqId);
        assertThat(otherDealer.awaitMessage("8", TIMEOUT).getString(FixTags.CL_ORD_ID)).isEqualTo(best);
        assertThat(dealer.awaitMessage("AJ", TIMEOUT).getString(694)).as("Done Away").isEqualTo("5");
        assertThat(requester.capturedMessages()).noneMatch(m -> "S".equals(m.msgType()));
    }

    private static ArtioFixTestClient client(final String compId) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", oePort, compId, VENUE,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDirectory);
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        ArtioVenueSessions.awaitAcquired(venue, VENUE, compId, TIMEOUT);
        return client;
    }
}
