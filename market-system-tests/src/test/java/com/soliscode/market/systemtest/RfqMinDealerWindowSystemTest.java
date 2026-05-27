package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.MinDealerTopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;

import quickfix.Message;
import quickfix.field.MsgType;
import quickfix.field.OrderQty;
import quickfix.field.QuoteID;
import quickfix.field.QuoteReqID;
import quickfix.field.Side;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RFQ-12: Min-dealer quote-window (W-2).
///
/// Configured via the `topology-a-min-dealer` profile with
/// `quote-window.default-type=MIN_DEALER`, `min-dealers=2`,
/// `timer-seconds=10`. The RFQ must close when the second dealer
/// submits an ACTIVE_TRADEABLE quote — well before the 10s outer-bound
/// timer would fire.
class RfqMinDealerWindowSystemTest extends MinDealerTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    private FixTestClient dealer1;
    private FixTestClient dealer2;

    @AfterEach
    void cleanup() {
        if (dealer1 != null) {
            dealer1.stop();
            dealer1 = null;
        }
        if (dealer2 != null) {
            dealer2.stop();
            dealer2 = null;
        }
    }

    @Test
    void rfq_minDealerWindowStrategy_picksBestSubset() throws Exception {
        dealer1 = additionalOrderEntryClient("MINCLIENT2");
        dealer2 = additionalOrderEntryClient("MINCLIENT3");
        orderEntryClient.clearCaptured();

        String quoteReqId = uniqueId();

        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);

        long start = System.currentTimeMillis();
        orderEntryClient.send(quoteRequest);

        Message broadcast1 = dealer1.awaitMessage("AI", LONG_TIMEOUT);
        Message broadcast2 = dealer2.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast1).isNotNull();
        assertThat(broadcast2).isNotNull();

        // Clear captured messages so subsequent awaitMessage calls return the
        // quote acks, not the earlier broadcasts.
        dealer1.clearCaptured();
        dealer2.clearCaptured();

        // Dealer 1 quotes TRADEABLE
        Message quote1 = new Message();
        quote1.getHeader().setField(new MsgType("S"));
        quote1.setString(131, broadcast1.getString(QuoteReqID.FIELD));
        quote1.setString(QuoteID.FIELD, "7301");
        quote1.setField(new Symbol("MSFT"));
        quote1.setDouble(133, 10.05);
        quote1.setDouble(132, 10.00);
        quote1.setDouble(OrderQty.FIELD, 100);
        quote1.setInt(537, 1);
        dealer1.send(quote1);
        assertThat(dealer1.awaitMessage("AI", TIMEOUT)).isNotNull();

        // Dealer 2 quotes TRADEABLE — this second tradeable quote should
        // close the window immediately under MIN_DEALER=2, well before the
        // 10s timer outer bound.
        dealer2.clearCaptured();
        Message quote2 = new Message();
        quote2.getHeader().setField(new MsgType("S"));
        quote2.setString(131, broadcast2.getString(QuoteReqID.FIELD));
        quote2.setString(QuoteID.FIELD, "7302");
        quote2.setField(new Symbol("MSFT"));
        quote2.setDouble(133, 10.03);
        quote2.setDouble(132, 10.01);
        quote2.setDouble(OrderQty.FIELD, 100);
        quote2.setInt(537, 1);
        dealer2.send(quote2);
        assertThat(dealer2.awaitMessage("AI", TIMEOUT)).isNotNull();

        // Requester HIT_LIFT on dealer 2's better quote (ask 10.03)
        Message hitLift = new Message();
        hitLift.getHeader().setField(new MsgType("AJ"));
        hitLift.setString(131, quoteReqId);
        hitLift.setString(QuoteID.FIELD, "7302");
        hitLift.setInt(694, 1);
        orderEntryClient.send(hitLift);

        Message fill = orderEntryClient.awaitMessage("8", LONG_TIMEOUT);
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
