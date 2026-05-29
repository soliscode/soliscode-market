package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.MinDealerTopologyASystemTest;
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

/// AC-RFQ-12: Min-dealer quote-window (W-2).
///
/// T-0131 — transport migrated to Artio. OE clients use
/// `artioOrderEntryClient` / `additionalArtioOrderEntryClient`; RFQ
/// message construction stays on QFJ (`new Message()` + tag setters)
/// because artiogen has no `QuoteRequest`/`Quote`/`QuoteResponse`
/// builders. The Artio `ArtioFixTestClient.send(Message)` overload
/// injects missing session header fields (BeginString, SenderCompID,
/// TargetCompID, MsgSeqNum, SendingTime) so the venue accepts the bytes.
class RfqMinDealerWindowSystemTest extends MinDealerTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Duration LONG_TIMEOUT = Duration.ofSeconds(10);

    @Test
    void rfq_minDealerWindowStrategy_picksBestSubset() throws Exception {
        ArtioFixTestClient dealer1 = additionalArtioOrderEntryClient("ARTIOMINCLIENT2");
        ArtioFixTestClient dealer2 = additionalArtioOrderEntryClient("ARTIOMINCLIENT3");
        artioOrderEntryClient.clearCaptured();

        String quoteReqId = uniqueId();

        Message quoteRequest = new Message();
        quoteRequest.getHeader().setField(new MsgType("R"));
        quoteRequest.setString(QuoteReqID.FIELD, quoteReqId);
        quoteRequest.setField(new Symbol("MSFT"));
        quoteRequest.setField(new Side('1'));
        quoteRequest.setDouble(OrderQty.FIELD, 100);

        long start = System.currentTimeMillis();
        artioOrderEntryClient.send(quoteRequest);

        FixView broadcast1 = dealer1.awaitMessage("AI", LONG_TIMEOUT);
        FixView broadcast2 = dealer2.awaitMessage("AI", LONG_TIMEOUT);
        assertThat(broadcast1).isNotNull();
        assertThat(broadcast2).isNotNull();

        dealer1.clearCaptured();
        dealer2.clearCaptured();

        // Dealer 1 quotes TRADEABLE
        Message quote1 = new Message();
        quote1.getHeader().setField(new MsgType("S"));
        quote1.setString(131, broadcast1.getString(FixTags.QUOTE_REQ_ID));
        quote1.setString(QuoteID.FIELD, "7301");
        quote1.setField(new Symbol("MSFT"));
        quote1.setDouble(133, 10.05);
        quote1.setDouble(132, 10.00);
        quote1.setDouble(OrderQty.FIELD, 100);
        quote1.setInt(537, 1);
        dealer1.send(quote1);
        assertThat(dealer1.awaitMessage("AI", TIMEOUT)).isNotNull();

        // Dealer 2 quotes TRADEABLE — second tradeable closes the window under
        // MIN_DEALER=2, well before the 10s timer outer bound.
        dealer2.clearCaptured();
        Message quote2 = new Message();
        quote2.getHeader().setField(new MsgType("S"));
        quote2.setString(131, broadcast2.getString(FixTags.QUOTE_REQ_ID));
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
        artioOrderEntryClient.send(hitLift);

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
