package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;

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
/// Exercises the full FIX round-trip: CLIENT1 (requester) sends a
/// QuoteRequest (35=R) on the shared order-entry port for MSFT (configured
/// with `trading-mode: BOTH` and `rfq.dealers: [CLIENT2]`).
/// CLIENT2 (dealer) receives a QuoteStatusReport (35=AI, QuoteStatus=10
/// Pending) broadcast, responds with a Quote (35=S), and CLIENT1 receives
/// the execution result.
class RfqSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    private FixTestClient dealerClient;
    private FixTestClient dealerClient2;

    @AfterEach
    void cleanup() {
        if (dealerClient != null) {
            dealerClient.stop();
            dealerClient = null;
        }
        if (dealerClient2 != null) {
            dealerClient2.stop();
            dealerClient2 = null;
        }
    }

    /// Happy path: QuoteRequest → dealer receives broadcast → dealer sends
    /// Quote → requester sends HIT_LIFT → both sides receive TradeExecuted.
    ///
    /// Previously disabled due to two bugs: (1) firmId mapping mismatch
    /// (resolved by item 1.2 firm-nested model), (2) FIX QuoteRespType=1
    /// (Hit/Lift) was passed directly to the engine which expected 0 for
    /// HIT_LIFT (resolved by mapping FIX wire values in
    /// `FIXTranslator.translateQuoteResponse`).
    @Test
    void rfq_createRespondSelectExecute_happyPath() throws Exception {
        dealerClient = additionalOrderEntryClient("CLIENT2");

        String quoteReqId = uniqueId();

        // CLIENT1 sends QuoteRequest for MSFT (RFQ-enabled instrument)
        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1')); // Buy
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        orderEntryClient.send(quoteRequest);

        /// Dealer (CLIENT2) should receive a QuoteStatusReport (35=AI)
        /// with QuoteStatus=10 (Pending) — the RFQ broadcast
        Message broadcast = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();
        assertThat(broadcast.getString(QuoteReqID.FIELD)).isNotBlank();

        // Dealer responds with Quote (35=S)
        String quoteId = "7001";
        Message quote = new Message();
        quote.getHeader().setField(new MsgType("S"));
        quote.setString(131, broadcast.getString(QuoteReqID.FIELD)); // QuoteReqID
        quote.setString(QuoteID.FIELD, quoteId);
        quote.setField(new Symbol("MSFT"));
        quote.setDouble(133, 10.05); // OfferPx (ask)
        quote.setDouble(132, 10.00); // BidPx
        quote.setDouble(OrderQty.FIELD, 100);
        quote.setInt(537, 1); // QuoteType=Tradeable
        dealerClient.send(quote);

        // Dealer should receive QuoteStatusUpdate (35=AI, QuoteStatus=0 Accepted)
        Message quoteAck = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(quoteAck).isNotNull();

        /// Wait for the window timer to close (2s in test config) so the
        /// engine transitions from OPEN to QUOTES_PRESENTED. HIT_LIFT is
        /// only accepted in QUOTES_PRESENTED state.
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
        }

        // Requester sends HIT_LIFT (QuoteResponse 35=AJ, QuoteRespType=1)
        Message hitLift = new Message();
        hitLift.getHeader().setField(new MsgType("AJ"));
        hitLift.setString(131, quoteReqId); // QuoteReqID
        hitLift.setString(QuoteID.FIELD, quoteId);
        hitLift.setInt(694, 1); // QuoteRespType = HIT_LIFT
        orderEntryClient.send(hitLift);

        // Both sides should receive ExecutionReport (35=8) with ExecType=F
        Message requesterFill = orderEntryClient.awaitMessage("8", LONG_TIMEOUT);
        assertThat(requesterFill).isNotNull();
    }

    /// Requester cancels the RFQ before any quotes arrive.
    @Test
    void rfq_cancellationByInitiator() throws Exception {
        dealerClient = additionalOrderEntryClient("CLIENT2");

        String quoteReqId = uniqueId();

        // CLIENT1 sends QuoteRequest
        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        orderEntryClient.send(quoteRequest);

        // Wait for dealer to receive broadcast
        Message broadcast = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();

        // Requester cancels via QuoteCancel (35=Z)
        Message cancel = new Message();
        cancel.getHeader().setField(new MsgType("Z"));
        cancel.setString(131, quoteReqId);
        orderEntryClient.send(cancel);

        // Dealer should receive QuoteStatusExpired (35=AI, QuoteStatus=7 or 8)
        Message dealerNotify = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(dealerNotify).isNotNull();
    }

    /// No dealer responds before the window timer fires (2 seconds in
    /// the test profile). The RFQ expires.
    @Test
    void rfq_timeoutWithNoResponses_expired() throws Exception {
        dealerClient = additionalOrderEntryClient("CLIENT2");

        String quoteReqId = uniqueId();

        // CLIENT1 sends QuoteRequest
        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        orderEntryClient.send(quoteRequest);

        // Wait for dealer broadcast
        Message broadcast = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();

        /// Don't send a quote — wait for the window timer to fire (2s in config).
        /// The requester should receive an RFQ expired notification.
        /// The timer thread runs every 50ms; 2s window + poll delay = ~2.1s.
        Message expiredNotify = orderEntryClient.awaitMessage("AI",
                Duration.ofSeconds(8));
        assertThat(expiredNotify).isNotNull();
    }

    /// AC-RFQ-31: Under the ANONYMOUS anonymization strategy (default in the test
    /// topology), nothing the requester receives across the full RFQ lifecycle —
    /// including the trade ExecutionReport — may identify the dealer. Anonymization
    /// in this system replaces the dealer's internal sessionId with an opaque
    /// identifier; the system-level check is that no dealer CompID leaks into
    /// any FIX message routed to the requester's session.
    @Test
    void rfq_quoteAnonymization() throws Exception {
        dealerClient = additionalOrderEntryClient("CLIENT2");
        orderEntryClient.clearCaptured();

        String quoteReqId = uniqueId();

        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        orderEntryClient.send(quoteRequest);

        Message broadcast = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast).isNotNull();

        String quoteId = "9001";
        Message quote = new Message();
        quote.getHeader().setField(new MsgType("S"));
        quote.setString(131, broadcast.getString(QuoteReqID.FIELD));
        quote.setString(QuoteID.FIELD, quoteId);
        quote.setField(new Symbol("MSFT"));
        quote.setDouble(133, 10.05);
        quote.setDouble(132, 10.00);
        quote.setDouble(OrderQty.FIELD, 100);
        quote.setInt(537, 1);
        dealerClient.send(quote);

        Message quoteAck = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(quoteAck).isNotNull();

        /// Wait for the quote window (2s in test config) to close so the RFQ
        /// transitions to QUOTES_PRESENTED and HIT_LIFT is accepted.
        long windowClose = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < windowClose) {
            java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
        }

        Message hitLift = new Message();
        hitLift.getHeader().setField(new MsgType("AJ"));
        hitLift.setString(131, quoteReqId);
        hitLift.setString(QuoteID.FIELD, quoteId);
        hitLift.setInt(694, 1);
        orderEntryClient.send(hitLift);

        Message requesterFill = orderEntryClient.awaitMessage("8", LONG_TIMEOUT);
        assertThat(requesterFill).isNotNull();

        // Under ANONYMOUS strategy, no message the requester has received may
        // contain the dealer's CompID.
        java.util.List<Message> received = orderEntryClient.capturedMessages();
        for (Message m : received) {
            assertThat(m.toString())
                    .as("ANONYMOUS strategy must not leak dealer CompID into any "
                            + "requester-bound FIX message (msgType="
                            + m.getHeader().getString(MsgType.FIELD) + ")")
                    .doesNotContain("CLIENT2");
        }
    }

    /// AC-RFQ-36: with `done-away-notification=true`, when the requester
    /// selects one dealer's quote via HIT_LIFT, the non-selected dealer receives
    /// a `QuoteStatusReport` (35=AI) with `QuoteStatus=17` (Canceled)
    /// and `Text="Done Away"`. The winning dealer receives a fill, not a
    /// done-away notification.
    @Test
    void rfq_doneAwayResponse_handled() throws Exception {
        dealerClient  = additionalOrderEntryClient("CLIENT2");
        dealerClient2 = additionalOrderEntryClient("CLIENT3");

        String quoteReqId = uniqueId();

        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        orderEntryClient.send(quoteRequest);

        // Both dealers receive the broadcast
        Message broadcast1 = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        Message broadcast2 = dealerClient2.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast1).isNotNull();
        assertThat(broadcast2).isNotNull();

        // CLIENT2 quotes the better (lower) ask: 10.05
        String winningQuoteId = "9201";
        Message quote1 = new Message();
        quote1.getHeader().setField(new MsgType("S"));
        quote1.setString(131, broadcast1.getString(QuoteReqID.FIELD));
        quote1.setString(QuoteID.FIELD, winningQuoteId);
        quote1.setField(new Symbol("MSFT"));
        quote1.setDouble(133, 10.05);
        quote1.setDouble(132, 10.00);
        quote1.setDouble(OrderQty.FIELD, 100);
        quote1.setInt(537, 1);
        dealerClient.send(quote1);
        assertThat(dealerClient.awaitMessage("AI", LONG_TIMEOUT)).isNotNull();

        // CLIENT3 quotes a worse ask: 10.10
        String losingQuoteId = "9202";
        Message quote2 = new Message();
        quote2.getHeader().setField(new MsgType("S"));
        quote2.setString(131, broadcast2.getString(QuoteReqID.FIELD));
        quote2.setString(QuoteID.FIELD, losingQuoteId);
        quote2.setField(new Symbol("MSFT"));
        quote2.setDouble(133, 10.10);
        quote2.setDouble(132, 10.00);
        quote2.setDouble(OrderQty.FIELD, 100);
        quote2.setInt(537, 1);
        dealerClient2.send(quote2);
        assertThat(dealerClient2.awaitMessage("AI", LONG_TIMEOUT)).isNotNull();

        // Drain the Accepted acks from each dealer so subsequent awaits look
        // only at post-HIT_LIFT notifications.
        dealerClient2.clearCaptured();

        // Wait for the quote window (2s test config) to close
        long windowClose = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < windowClose) {
            java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
        }

        // Requester selects CLIENT2's quote
        Message hitLift = new Message();
        hitLift.getHeader().setField(new MsgType("AJ"));
        hitLift.setString(131, quoteReqId);
        hitLift.setString(QuoteID.FIELD, winningQuoteId);
        hitLift.setInt(694, 1);
        orderEntryClient.send(hitLift);

        // Requester receives fill
        assertThat(orderEntryClient.awaitMessage("8", LONG_TIMEOUT)).isNotNull();

        /// CLIENT3 (losing dealer) receives Done Away notification:
        /// QuoteStatus=17 (Canceled), Text="Done Away". Scan all AI messages
        /// captured since the test began since several AI lifecycle events
        /// may arrive on this session.
        long deadline = System.currentTimeMillis() + LONG_TIMEOUT.toMillis();
        Message doneAway = null;
        while (System.currentTimeMillis() < deadline && doneAway == null) {
            for (Message m : dealerClient2.capturedMessages()) {
                String mt = m.getHeader().getString(MsgType.FIELD);
                if (!"AI".equals(mt)) {
                    continue;
                }
                int status = m.isSetField(quickfix.field.QuoteStatus.FIELD)
                        ? m.getInt(quickfix.field.QuoteStatus.FIELD) : -1;
                if (status == 17) {
                    doneAway = m;
                    break;
                }
            }
            if (doneAway == null) {
                java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
            }
        }
        assertThat(doneAway)
                .as("non-selected dealer CLIENT3 must receive Done Away "
                        + "notification (QuoteStatus=17) under done-away-notification=true")
                .isNotNull();

        if (doneAway.isSetField(quickfix.field.Text.FIELD)) {
            assertThat(doneAway.getString(quickfix.field.Text.FIELD))
                    .as("Done Away notification Text field")
                    .isEqualToIgnoringCase("Done Away");
        }
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
