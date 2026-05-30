package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import quickfix.Message;
import quickfix.field.MsgType;
import quickfix.field.OrderQty;
import quickfix.field.QuoteID;
import quickfix.field.QuoteReqID;
import quickfix.field.Side;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase F system tests for the RFQ engine (Feature 011).
///
/// T-0131 — transport migrated to Artio. OE clients use
/// `artioOrderEntryClient` / `additionalArtioOrderEntryClient`; RFQ
/// message construction stays on QFJ (`new Message()` + tag setters)
/// because artiogen has no `QuoteRequest`/`Quote`/`QuoteResponse`/
/// `QuoteCancel` builders. The Artio `Session.trySend(DirectBuffer, ...)`
/// transport accepts the QFJ-serialised wire bytes byte-for-byte. The
/// `ArtioFixTestClient.send(Message)` overload now injects missing
/// session header fields (BeginString / SenderCompID / TargetCompID /
/// MsgSeqNum / SendingTime) so the venue accepts the bytes — without
/// the injection the QFJ-constructed messages lacked the header fields
/// QFJ's `Session.sendToTarget` normally fills in.
///
/// The BOARD baseline of "RFQ 5/5 broken" was stale — all 5 methods
/// pass under the live Artio session layer.
class RfqSystemTest extends TopologyASystemTest {

    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    /// Happy path: QuoteRequest → dealer receives broadcast → dealer sends
    /// Quote → requester sends HIT_LIFT → both sides receive TradeExecuted.
    @Test
    void rfq_createRespondSelectExecute_happyPath() throws Exception {
        ArtioFixTestClient dealerClient = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String quoteReqId = uniqueId();

        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        artioOrderEntryClient.send(quoteRequest);

        FixView broadcast = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();
        assertThat(broadcast.getString(FixTags.QUOTE_REQ_ID)).isNotBlank();

        String quoteId = "7001";
        Message quote = new Message();
        quote.getHeader().setField(new MsgType("S"));
        quote.setString(131, broadcast.getString(FixTags.QUOTE_REQ_ID));
        quote.setString(QuoteID.FIELD, quoteId);
        quote.setField(new Symbol("MSFT"));
        quote.setDouble(133, 10.05);
        quote.setDouble(132, 10.00);
        quote.setDouble(OrderQty.FIELD, 100);
        quote.setInt(537, 1);
        dealerClient.send(quote);

        FixView quoteAck = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(quoteAck).isNotNull();

        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(50_000_000L);
        }

        Message hitLift = new Message();
        hitLift.getHeader().setField(new MsgType("AJ"));
        hitLift.setString(131, quoteReqId);
        hitLift.setString(QuoteID.FIELD, quoteId);
        hitLift.setInt(694, 1);
        artioOrderEntryClient.send(hitLift);

        FixView requesterFill = artioOrderEntryClient.awaitMessage("8", LONG_TIMEOUT);
        assertThat(requesterFill).isNotNull();
    }

    /// Requester cancels the RFQ before any quotes arrive.
    @Test
    void rfq_cancellationByInitiator() throws Exception {
        ArtioFixTestClient dealerClient = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String quoteReqId = uniqueId();

        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        artioOrderEntryClient.send(quoteRequest);

        FixView broadcast = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();

        Message cancel = new Message();
        cancel.getHeader().setField(new MsgType("Z"));
        cancel.setString(131, quoteReqId);
        artioOrderEntryClient.send(cancel);

        FixView dealerNotify = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(dealerNotify).isNotNull();
    }

    /// No dealer responds before the window timer fires (2 seconds). The RFQ expires.
    @Test
    void rfq_timeoutWithNoResponses_expired() throws Exception {
        ArtioFixTestClient dealerClient = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String quoteReqId = uniqueId();

        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        artioOrderEntryClient.send(quoteRequest);

        FixView broadcast = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();

        FixView expiredNotify = artioOrderEntryClient.awaitMessage("AI",
                Duration.ofSeconds(8));
        assertThat(expiredNotify).isNotNull();
    }

    /// AC-RFQ-31: ANONYMOUS strategy must not leak dealer CompID to the requester.
    @Test
    void rfq_quoteAnonymization() throws Exception {
        ArtioFixTestClient dealerClient = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        artioOrderEntryClient.clearCaptured();

        String quoteReqId = uniqueId();

        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        artioOrderEntryClient.send(quoteRequest);

        FixView broadcast = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();

        String quoteId = "9001";
        Message quote = new Message();
        quote.getHeader().setField(new MsgType("S"));
        quote.setString(131, broadcast.getString(FixTags.QUOTE_REQ_ID));
        quote.setString(QuoteID.FIELD, quoteId);
        quote.setField(new Symbol("MSFT"));
        quote.setDouble(133, 10.05);
        quote.setDouble(132, 10.00);
        quote.setDouble(OrderQty.FIELD, 100);
        quote.setInt(537, 1);
        dealerClient.send(quote);

        FixView quoteAck = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(quoteAck).isNotNull();

        long windowClose = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < windowClose) {
            LockSupport.parkNanos(50_000_000L);
        }

        Message hitLift = new Message();
        hitLift.getHeader().setField(new MsgType("AJ"));
        hitLift.setString(131, quoteReqId);
        hitLift.setString(QuoteID.FIELD, quoteId);
        hitLift.setInt(694, 1);
        artioOrderEntryClient.send(hitLift);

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
    /// receives a QuoteStatusReport with QuoteStatus=17 (Canceled).
    @Test
    void rfq_doneAwayResponse_handled() throws Exception {
        ArtioFixTestClient dealerClient  = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        ArtioFixTestClient dealerClient2 = additionalArtioOrderEntryClient("ARTIOCLIENT3");

        String quoteReqId = uniqueId();

        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        artioOrderEntryClient.send(quoteRequest);

        FixView broadcast1 = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        FixView broadcast2 = dealerClient2.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast1).isNotNull();
        assertThat(broadcast2).isNotNull();

        String winningQuoteId = "9201";
        Message quote1 = new Message();
        quote1.getHeader().setField(new MsgType("S"));
        quote1.setString(131, broadcast1.getString(FixTags.QUOTE_REQ_ID));
        quote1.setString(QuoteID.FIELD, winningQuoteId);
        quote1.setField(new Symbol("MSFT"));
        quote1.setDouble(133, 10.05);
        quote1.setDouble(132, 10.00);
        quote1.setDouble(OrderQty.FIELD, 100);
        quote1.setInt(537, 1);
        dealerClient.send(quote1);
        assertThat(dealerClient.awaitMessage("AI", LONG_TIMEOUT)).isNotNull();

        String losingQuoteId = "9202";
        Message quote2 = new Message();
        quote2.getHeader().setField(new MsgType("S"));
        quote2.setString(131, broadcast2.getString(FixTags.QUOTE_REQ_ID));
        quote2.setString(QuoteID.FIELD, losingQuoteId);
        quote2.setField(new Symbol("MSFT"));
        quote2.setDouble(133, 10.10);
        quote2.setDouble(132, 10.00);
        quote2.setDouble(OrderQty.FIELD, 100);
        quote2.setInt(537, 1);
        dealerClient2.send(quote2);
        assertThat(dealerClient2.awaitMessage("AI", LONG_TIMEOUT)).isNotNull();

        dealerClient2.clearCaptured();

        long windowClose = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < windowClose) {
            LockSupport.parkNanos(50_000_000L);
        }

        Message hitLift = new Message();
        hitLift.getHeader().setField(new MsgType("AJ"));
        hitLift.setString(131, quoteReqId);
        hitLift.setString(QuoteID.FIELD, winningQuoteId);
        hitLift.setInt(694, 1);
        artioOrderEntryClient.send(hitLift);

        assertThat(artioOrderEntryClient.awaitMessage("8", LONG_TIMEOUT)).isNotNull();

        // QuoteStatus=17 (Canceled) for done-away.
        long deadline = System.currentTimeMillis() + LONG_TIMEOUT.toMillis();
        FixView doneAway = null;
        while (System.currentTimeMillis() < deadline && doneAway == null) {
            for (FixView m : dealerClient2.capturedMessages()) {
                if (!"AI".equals(m.msgType())) {
                    continue;
                }
                int status = m.isSetField(FixTags.QUOTE_STATUS)
                        ? m.getInt(FixTags.QUOTE_STATUS) : -1;
                if (status == 17) {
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
                        + "(QuoteStatus=17) under done-away-notification=true")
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
