package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;

import quickfix.Message;
import quickfix.field.MsgType;
import quickfix.field.OrderQty;
import quickfix.field.QuoteID;
import quickfix.field.QuoteReqID;
import quickfix.field.Side;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code RfqSystemTest} (Feature 011).
///
/// CCLIENT1 (requester, Firm Alpha), CCLIENT2/3 (dealers, Firm Beta).
/// MSFT is configured with {@code trading-mode: BOTH} and
/// {@code rfq.dealers: [CCLIENT2, CCLIENT3]} in the primary YAML.
@Tag("system")
class TopologyCRfqSystemTest extends TopologyCRelaySystemTest {

    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    private FixTestClient dealerClient;
    private FixTestClient dealerClient2;

    @AfterEach
    void cleanup() {
        // Cached clients managed by the harness — don't call stop().
        dealerClient = null;
        dealerClient2 = null;
    }

    @Test
    void rfq_createRespondSelectExecute_happyPath() throws Exception {
        dealerClient = additionalOrderEntryClient("CCLIENT2");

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
        assertThat(broadcast.getString(QuoteReqID.FIELD)).isNotBlank();

        String quoteId = "7001";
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

        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline) {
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
    }

    @Test
    void rfq_cancellationByInitiator() throws Exception {
        dealerClient = additionalOrderEntryClient("CCLIENT2");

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

        Message cancel = new Message();
        cancel.getHeader().setField(new MsgType("Z"));
        cancel.setString(131, quoteReqId);
        orderEntryClient.send(cancel);

        Message dealerNotify = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(dealerNotify).isNotNull();
    }

    @Test
    void rfq_timeoutWithNoResponses_expired() throws Exception {
        dealerClient = additionalOrderEntryClient("CCLIENT2");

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

        Message expiredNotify = orderEntryClient.awaitMessage("AI",
                Duration.ofSeconds(8));
        assertThat(expiredNotify).isNotNull();
    }

    @Test
    void rfq_quoteAnonymization() throws Exception {
        dealerClient = additionalOrderEntryClient("CCLIENT2");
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

        java.util.List<Message> received = orderEntryClient.capturedMessages();
        for (Message m : received) {
            assertThat(m.toString())
                    .as("ANONYMOUS strategy must not leak dealer CompID into any "
                            + "requester-bound FIX message (msgType="
                            + m.getHeader().getString(MsgType.FIELD) + ")")
                    .doesNotContain("CCLIENT2");
        }
    }

    @Test
    void rfq_doneAwayResponse_handled() throws Exception {
        dealerClient  = additionalOrderEntryClient("CCLIENT2");
        dealerClient2 = additionalOrderEntryClient("CCLIENT3");

        String quoteReqId = uniqueId();

        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);
        orderEntryClient.send(quoteRequest);

        Message broadcast1 = dealerClient.awaitMessage("AI", LONG_TIMEOUT);
        Message broadcast2 = dealerClient2.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast1).isNotNull();
        assertThat(broadcast2).isNotNull();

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

        dealerClient2.clearCaptured();

        long windowClose = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < windowClose) {
            java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L);
        }

        Message hitLift = new Message();
        hitLift.getHeader().setField(new MsgType("AJ"));
        hitLift.setString(131, quoteReqId);
        hitLift.setString(QuoteID.FIELD, winningQuoteId);
        hitLift.setInt(694, 1);
        orderEntryClient.send(hitLift);

        assertThat(orderEntryClient.awaitMessage("8", LONG_TIMEOUT)).isNotNull();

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
                .as("non-selected dealer CCLIENT3 must receive Done Away "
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
