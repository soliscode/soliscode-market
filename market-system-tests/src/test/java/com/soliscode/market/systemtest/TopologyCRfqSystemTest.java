package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteCancelBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code RfqSystemTest} (Feature 011).
///
/// CCLIENT1 (requester, Firm Alpha), CCLIENT2/3 (dealers, Firm Beta).
/// MSFT is configured with {@code trading-mode: BOTH} and the relevant
/// dealers in the primary YAML's `rfq.dealers` list.
///
/// T-0131 / T-0136 — fully Artio-native. RFQ messages built via the new
/// `ArtioQuoteRequestBuilder` / `ArtioQuoteBuilder` /
/// `ArtioQuoteCancelBuilder` / `ArtioQuoteResponseBuilder`. The FIX44.xml
/// dictionary extends `QuoteResponse` with `QuoteReqID (131)` so the
/// strict encoder can stamp the venue's authoritative correlation tag.
///
/// The anonymization check uses `((ArtioFixView) m).bytes()` to read the
/// raw captured wire form.
@Tag("system")
class TopologyCRfqSystemTest extends TopologyCRelaySystemTest {

    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    /// T-0301: a dealer may not reuse a QuoteID (one id space per session), so each test instance,
    /// and each rerun, quotes with ids of its own.
    private final String q7001 = "7001-" + UUID.randomUUID().toString().substring(0, 8);
    private final String q9001 = "9001-" + UUID.randomUUID().toString().substring(0, 8);

    private ArtioFixTestClient dealerClient;
    private ArtioFixTestClient dealerClient2;

    @AfterEach
    void cleanup() {
        // Cached clients managed by the harness — don't call stop().
        dealerClient = null;
        dealerClient2 = null;
    }

    @Test
    void rfq_createRespondSelectExecute_happyPath() throws Exception {
        dealerClient = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String quoteReqId = uniqueId();

        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100)
                .build());

        FixView broadcast = dealerClient.awaitMessage("R", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();
        assertThat(broadcast.getString(FixTags.QUOTE_REQ_ID)).isNotBlank();

        String quoteId = q7001;
        dealerClient.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(quoteId).symbol("MSFT")
                .bidPx("10").offerPx("15").orderQty(100)
                .quoteType(1)
                .build());

        FixView quoteAck = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(quoteAck).isNotNull();

        // Wait for the quote-collection window to close (timer-seconds=2 in
        // application-topology-c-primary.yml's RFQ config).
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
        }

        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create()
                .quoteReqId(quoteReqId)
                .quoteId(artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, null, LONG_TIMEOUT)).quoteRespType(1)
                .build());

        FixView requesterFill = artioOrderEntryClient.awaitMessage("8", LONG_TIMEOUT);
        assertThat(requesterFill).isNotNull();
    }

    @Test
    void rfq_cancellationByInitiator() throws Exception {
        dealerClient = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String quoteReqId = uniqueId();

        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100)
                .build());

        FixView broadcast = dealerClient.awaitMessage("R", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();

        // T-0301 (ADR 047): a QuoteCancel is the dealer's; the requester's is refused, and the
        // requester ends its RFQ with QuoteResponse QuoteRespType 6 (Pass).
        artioOrderEntryClient.send(ArtioQuoteCancelBuilder.create()
                .quoteReqId(quoteReqId)
                .build());
        FixView refused = artioOrderEntryClient.awaitMessage("j", LONG_TIMEOUT);
        assertThat(refused.getString(380)).as("BusinessRejectReason: Not Authorized").isEqualTo("6");

        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create()
                .quoteReqId(quoteReqId).quoteRespType(6)
                .build());
        String venueQuoteReqId = broadcast.getString(FixTags.QUOTE_REQ_ID);
        String late = "LATE-" + uniqueId();
        long deadline = System.nanoTime() + LONG_TIMEOUT.toNanos();
        boolean refusedAfterPass = false;
        while (!refusedAfterPass && System.nanoTime() < deadline) {
            dealerClient.clearCaptured();
            dealerClient.send(ArtioQuoteBuilder.create()
                    .quoteReqId(venueQuoteReqId).quoteId(late + System.nanoTime()).symbol("MSFT")
                    .bidPx("10").offerPx("15").orderQty(100).quoteType(1)
                    .build());
            FixView ack = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
            refusedAfterPass = "5".equals(ack.getString(297));
        }
        assertThat(refusedAfterPass).as("after the pass the RFQ takes no quotes").isTrue();
    }

    @Test
    void rfq_timeoutWithNoResponses_expired() throws Exception {
        dealerClient = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String quoteReqId = uniqueId();

        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100)
                .build());

        FixView broadcast = dealerClient.awaitMessage("R", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();

        // T-0302: the first report is the acknowledgement (297=0); the RFQ's end is 297=7.
        FixView expiredNotify = artioOrderEntryClient.awaitQuoteStatus(quoteReqId, "7",
                Duration.ofSeconds(8));
        assertThat(expiredNotify.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(quoteReqId);
    }

    @Test
    void rfq_quoteAnonymization() throws Exception {
        dealerClient = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        artioOrderEntryClient.clearCaptured();

        String quoteReqId = uniqueId();

        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100)
                .build());

        FixView broadcast = dealerClient.awaitMessage("R", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();

        String quoteId = q9001;
        dealerClient.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(quoteId).symbol("MSFT")
                .bidPx("10").offerPx("15").orderQty(100)
                .quoteType(1)
                .build());

        FixView quoteAck = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(quoteAck).isNotNull();

        long windowClose = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < windowClose) {
            java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
        }

        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create()
                .quoteReqId(quoteReqId)
                .quoteId(artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, null, LONG_TIMEOUT)).quoteRespType(1)
                .build());

        FixView requesterFill = artioOrderEntryClient.awaitMessage("8", LONG_TIMEOUT);
        assertThat(requesterFill).isNotNull();

        java.util.List<FixView> received = artioOrderEntryClient.capturedMessages();
        for (FixView m : received) {
            byte[] bytes = ((ArtioFixView) m).bytes();
            String wire = new String(bytes, java.nio.charset.StandardCharsets.US_ASCII);
            assertThat(wire)
                    .as("ANONYMOUS strategy must not leak dealer CompID into any "
                            + "requester-bound FIX message (msgType=" + m.msgType() + ")")
                    .doesNotContain("ARTIOCCLIENT2");
        }
    }

    @Test
    void rfq_doneAwayResponse_handled() throws Exception {
        dealerClient  = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        dealerClient2 = additionalArtioOrderEntryClient("ARTIOCCLIENT3");

        String quoteReqId = uniqueId();

        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create()
                .quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100)
                .build());

        FixView broadcast1 = dealerClient.awaitMessage("R", LONG_TIMEOUT);
        FixView broadcast2 = dealerClient2.awaitMessage("R", LONG_TIMEOUT);
        assertThat(broadcast1).isNotNull();
        assertThat(broadcast2).isNotNull();

        String winningQuoteId = "9201-" + uniqueId();
        dealerClient.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast1.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(winningQuoteId).symbol("MSFT")
                .bidPx("10").offerPx("15").orderQty(100)
                .quoteType(1)
                .build());
        assertThat(dealerClient.awaitMessage("AI", LONG_TIMEOUT)).isNotNull();

        String losingQuoteId = "9202-" + uniqueId();
        dealerClient2.send(ArtioQuoteBuilder.create()
                .quoteReqId(broadcast2.getString(FixTags.QUOTE_REQ_ID))
                .quoteId(losingQuoteId).symbol("MSFT")
                .bidPx("10").offerPx("20").orderQty(100)
                .quoteType(1)
                .build());
        assertThat(dealerClient2.awaitMessage("AI", LONG_TIMEOUT)).isNotNull();

        dealerClient2.clearCaptured();

        long windowClose = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < windowClose) {
            java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
        }

        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create()
                .quoteReqId(quoteReqId)
                .quoteId(artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, "15", LONG_TIMEOUT)).quoteRespType(1)
                .build());

        assertThat(artioOrderEntryClient.awaitMessage("8", LONG_TIMEOUT)).isNotNull();

        long deadline = System.currentTimeMillis() + LONG_TIMEOUT.toMillis();
        FixView doneAway = null;
        while (System.currentTimeMillis() < deadline && doneAway == null) {
            for (FixView m : dealerClient2.capturedMessages()) {
                // T-0302 (ADR 047): the done-away notice is QuoteResponse (35=AJ), QuoteRespType 5.
                if (!"AJ".equals(m.msgType())) {
                    continue;
                }
                int status = m.isSetField(694) ? Integer.parseInt(m.getString(694)) : -1;
                if (status == 5) {
                    doneAway = m;
                    break;
                }
            }
            if (doneAway == null) {
                java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
            }
        }
        assertThat(doneAway)
                .as("non-selected dealer ARTIOCCLIENT3 must receive Done Away "
                        + "notification (QuoteResponse 694=5) under done-away-notification=true")
                .isNotNull();

        if (doneAway.isSetField(FixTags.TEXT)) {
            assertThat(doneAway.getString(FixTags.TEXT))
                    .as("Done Away notification Text field")
                    .isEqualToIgnoringCase("Done Away");
        }
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
