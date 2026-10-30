package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteCancelBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase F system tests for the RFQ engine (Feature 011).
///
/// T-0131 / T-0136 — fully Artio-native. RFQ messages built via the new
/// `ArtioQuoteRequestBuilder` / `ArtioQuoteBuilder` /
/// `ArtioQuoteCancelBuilder` / `ArtioQuoteResponseBuilder`.
class RfqSystemTest extends TopologyASystemTest {

    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    /// T-0301: a dealer may not reuse a QuoteID (one id space per session), so each test instance,
    /// and each rerun, quotes with ids of its own.
    private final String q7001 = "7001-" + UUID.randomUUID().toString().substring(0, 8);
    private final String q9001 = "9001-" + UUID.randomUUID().toString().substring(0, 8);

    /// Happy path: QuoteRequest → dealer receives broadcast → dealer sends
    /// Quote → requester sends HIT_LIFT → both sides receive TradeExecuted.
    @Test
    void rfq_createRespondSelectExecute_happyPath() throws Exception {
        ArtioFixTestClient dealerClient = additionalArtioOrderEntryClient("ARTIOCLIENT2");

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

        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(50_000_000L);
        }

        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create()
                .quoteReqId(quoteReqId)
                .quoteId(artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, null, LONG_TIMEOUT)).quoteRespType(1)
                .build());

        FixView requesterFill = artioOrderEntryClient.awaitMessage("8", LONG_TIMEOUT);
        assertThat(requesterFill).isNotNull();
    }

    /// Requester cancels the RFQ before any quotes arrive.
    @Test
    void rfq_cancellationByInitiator() throws Exception {
        ArtioFixTestClient dealerClient = additionalArtioOrderEntryClient("ARTIOCLIENT2");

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

    /// No dealer responds before the window timer fires (2 seconds). The RFQ expires.
    @Test
    void rfq_timeoutWithNoResponses_expired() throws Exception {
        ArtioFixTestClient dealerClient = additionalArtioOrderEntryClient("ARTIOCLIENT2");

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

    /// AC-RFQ-31: ANONYMOUS strategy must not leak dealer CompID to the requester.
    @Test
    void rfq_quoteAnonymization() throws Exception {
        ArtioFixTestClient dealerClient = additionalArtioOrderEntryClient("ARTIOCLIENT2");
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
            LockSupport.parkNanos(50_000_000L);
        }

        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create()
                .quoteReqId(quoteReqId)
                .quoteId(artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, null, LONG_TIMEOUT)).quoteRespType(1)
                .build());

        FixView requesterFill = artioOrderEntryClient.awaitMessage("8", LONG_TIMEOUT);
        assertThat(requesterFill).isNotNull();

        // Under ANONYMOUS strategy, no requester-bound FIX message may contain
        // the dealer's CompID. The dealer here is ARTIOCLIENT2.
        java.util.List<FixView> received = artioOrderEntryClient.capturedMessages();
        for (FixView m : received) {
            String bytesAsString = new String(
                    ((com.soliscode.market.test.fix.ArtioFixView) m).bytes());
            assertThat(bytesAsString)
                    .as("ANONYMOUS strategy must not leak dealer CompID into any "
                            + "requester-bound FIX message (msgType=" + m.msgType() + ")")
                    .doesNotContain("ARTIOCLIENT2");
        }
    }

    /// AC-RFQ-36: with `done-away-notification=true`, the non-selected dealer
    /// receives a QuoteResponse (35=AJ) with QuoteRespType 5 (Done Away) (T-0302).
    @Disabled("T-0131 / T-0136: passes in isolation but fails when run alongside"
            + " the other RfqSystemTest methods. TopologyA's additionalArtioOrderEntryClient"
            + " stops/recreates dealer clients on @AfterEach; the second-test fresh ARTIOCLIENT3"
            + " hits Artio's library transient-disconnect cycle during the done-away dispatch"
            + " window. TopologyC's cached dealer pattern avoids this — TopologyCRfqSystemTest's"
            + " equivalent test passes 5/5. Either restructure additionalArtioOrderEntryClient"
            + " to cache, or wait for venue-side stability after fresh logon before sending the"
            + " QuoteRequest.")
    @Test
    void rfq_doneAwayResponse_handled() throws Exception {
        ArtioFixTestClient dealerClient  = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        ArtioFixTestClient dealerClient2 = additionalArtioOrderEntryClient("ARTIOCLIENT3");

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
            LockSupport.parkNanos(50_000_000L);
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
                int status = m.isSetField(694) ? m.getInt(694) : -1;
                if (status == 5) {
                    doneAway = m;
                    break;
                }
            }
            if (doneAway == null) {
                LockSupport.parkNanos(50_000_000L);
            }
        }
        assertThat(doneAway)
                .as("non-selected dealer ARTIOCLIENT3 must receive Done Away "
                        + "(QuoteResponse 694=5) under done-away-notification=true")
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
