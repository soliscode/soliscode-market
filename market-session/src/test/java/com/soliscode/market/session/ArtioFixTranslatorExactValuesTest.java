/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelReplaceRequestEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.session.artiogen.builder.QuoteResponseEncoder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// T-0288: an order, replace or RFQ message with a price or quantity the venue cannot hold exactly
/// is refused with the reason, never truncated; RFQ prices are checked like order prices.
@Tag("unit")
class ArtioFixTranslatorExactValuesTest {

    private static final String QUOTE_REQ_ID = "QR-288";
    /// T-0301: the venue's id for the RFQ each test opens (the first, in a fresh translator),
    /// which is the QuoteReqID dealers quote on.
    private static final String VENUE_RFQ = "R1";
    /// 0.01 tick, prices 1.00 to 1000.00 (fixed-point x10^9).
    private static final long TICK = PriceScale.parse("0.01");
    private static final long MIN_PRICE = PriceScale.parse("1");
    private static final long MAX_PRICE = PriceScale.parse("1000");

    @SuppressWarnings("NullAway")
    private ArtioFixTranslator translator;
    private final List<String> rejections = new ArrayList<>();
    private final List<Integer> codes = new ArrayList<>();
    private long acceptedPrice;

    @SuppressWarnings("NullAway")
    private SessionRegistry sessionRegistry;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", TICK, MIN_PRICE, MAX_PRICE, 1, 0, TradingMode.BOTH,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membershipService.applyAccountCreated(
                new Account(1, 1, "ACCT1", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L), Principal.SYSTEM);
        sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("MARKET", "CLIENT1")));
        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);
        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry, new KillSwitchRegistry(), membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        translator = new ArtioFixTranslator(instrumentService, membershipService, sessionRegistry,
                new OrderContextStore(), preTradeValidator, new PriceCapturingFactory());
    }

    // ---------------------------------------------------------------- orders

    @Test
    @DisplayName("a price with more decimals than the venue holds is rejected with the reason")
    void aPriceWithMoreDecimalsThanTheVenueHoldsIsRejectedWithTheReason() {
        assertThat(newOrder(order("C-1", 100).price(995156250001L, 10), 1L)).isNull();
        assertThat(rejections).containsExactly("ORDER:Price 99.5156250001 has more decimals than the venue's 9");
        assertThat(codes).as("the code of a tick failure: OrdRejReason 0").containsExactly(0);
    }

    @Test
    @DisplayName("a binary tick price is held exactly and judged only against the tick")
    void aBinaryTickPriceIsHeldExactlyAndJudgedOnlyAgainstTheTick() {
        // 99.515625 (1/64ths) had more decimals than the old scale's 4; now it is exact, and the
        // only objection is the instrument's 0.01 tick.
        assertThat(newOrder(order("C-1B", 100).price(99515625L, 6), 1L)).isNull();
        assertThat(rejections).containsExactly("ORDER:Price not a multiple of tick size");
    }

    @Test
    @DisplayName("a price that truncated onto a tick is now rejected")
    void aPriceThatTruncatedOntoATickIsNowRejected() {
        // 100.0100000001 truncated would be 100.01, on the 0.01 tick; it is refused instead.
        assertThat(newOrder(order("C-2", 100).price(1000100000001L, 10), 2L)).isNull();
        assertThat(rejections).containsExactly("ORDER:Price 100.0100000001 has more decimals than the venue's 9");
    }

    @Test
    @DisplayName("trailing zeros are not extra decimals")
    void trailingZerosAreNotExtraDecimals() {
        assertThat(newOrder(order("C-3", 100).price(1005000000000L, 10), 3L)).isNotNull();
        assertThat(rejections).isEmpty();
        assertThat(acceptedPrice).as("100.5000000000").isEqualTo(PriceScale.parse("100.5"));
    }

    @Test
    @DisplayName("a price too large to hold is rejected as exceeding a limit not an internal error")
    void aPriceTooLargeToHoldIsRejectedAsExceedingALimitNotAnInternalError() {
        assertThat(newOrder(order("C-4", 100).price(Long.MAX_VALUE / 10, 0), 4L)).isNull();
        assertThat(rejections).singleElement().asString()
                .isEqualTo("ORDER:Price 922337203685477580 is too large for the venue to hold");
        assertThat(codes).containsExactly(3);
    }

    @Test
    @DisplayName("a fractional order qty is rejected never truncated")
    void aFractionalOrderQtyIsRejectedNeverTruncated() {
        NewOrderSingleEncoder enc = order("C-5", 0).price(100L, 0);
        enc.orderQtyData().orderQty(1005L, 1);
        assertThat(newOrder(enc, 5L)).isNull();
        assertThat(rejections).containsExactly("ORDER:OrderQty 100.5 is not a whole number");
    }

    @Test
    @DisplayName("a fractional min qty or max floor is rejected")
    void aFractionalMinQtyOrMaxFloorIsRejected() {
        assertThat(newOrder(order("C-6", 100).price(100L, 0).minQty(105L, 1), 6L)).isNull();
        assertThat(newOrder(order("C-7", 100).price(100L, 0).maxFloor(255L, 1), 7L)).isNull();
        assertThat(rejections).containsExactly(
                "ORDER:MinQty 10.5 is not a whole number", "ORDER:MaxFloor 25.5 is not a whole number");
    }

    @Test
    @DisplayName("a peg offset that is not whole ticks is rejected as feature 025 says")
    void aPegOffsetThatIsNotWholeTicksIsRejectedAsFeature025Says() {
        NewOrderSingleEncoder enc = order("C-8", 100);
        enc.ordType('P');
        enc.pegInstructions().pegOffsetValue(15L, 1);
        assertThat(newOrder(enc, 8L)).isNull();
        assertThat(rejections).containsExactly("ORDER:Peg offset must be a whole number of ticks");
        assertThat(codes).containsExactly(0);
    }

    @Test
    @DisplayName("a replace with an inexact price is rejected with the reason")
    void aReplaceWithAnInexactPriceIsRejectedWithTheReason() {
        assertThat(newOrder(order("C-9", 100).price(100L, 0), 9L)).isNotNull();
        OrderCancelReplaceRequestEncoder enc = new OrderCancelReplaceRequestEncoder();
        enc.origClOrdID("C-9");
        enc.clOrdID("C-9R");
        enc.handlInst('1');
        enc.instrument().symbol("AAPL");
        enc.side('1');
        enc.ordType('2');
        enc.orderQtyData().orderQty(100L, 0);
        enc.price(1001234500001L, 10);
        enc.transactTime("20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII));
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);

        MatchingCommand cmd = translator.translateCancelReplace(f.buffer(), f.offset(), f.length(),
                1, 0, "CLIENT1", 0, null, callback());

        assertThat(cmd).isNull();
        assertThat(rejections).containsExactly("CANCEL:" + OeCodes.CXL_REJ_OTHER
                + ":Price 100.1234500001 has more decimals than the venue's 9");
    }

    // ------------------------------------------------------------------- RFQ

    @Test
    @DisplayName("a quote request with a fractional quantity is rejected")
    void aQuoteRequestWithAFractionalQuantityIsRejected() {
        QuoteRequestEncoder enc = new QuoteRequestEncoder();
        enc.quoteReqID(QUOTE_REQ_ID);
        QuoteRequestEncoder.RelatedSymGroupEncoder group = enc.relatedSymGroup(1);
        group.instrument().symbol("AAPL");
        group.side('1');
        group.orderQtyData().orderQty(105L, 1);
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);

        assertThat(translator.translateQuoteRequest(f.buffer(), f.offset(), f.length(), 1, 0, "CLIENT1",
                null, callback())).isNull();
        assertThat(rejections).containsExactly("ORDER:OrderQty 10.5 is not a whole number");
    }

    @Test
    @DisplayName("a quote with an inexact price is refused with a rejecting status report")
    void aQuoteWithAnInexactPriceIsRefusedWithARejectingStatusReport() {
        openRfq();
        assertThat(quote(quoteMsg("7").bidPx(1001234567891L, 10).offerPx(101L, 0))).isNull();
        assertThat(rejections).containsExactly("QUOTE:" + VENUE_RFQ + ":7:BidPx 100.1234567891 has more "
                + "decimals than the venue's 9");
    }

    @Test
    @DisplayName("a quote with a fractional size is refused")
    void aQuoteWithAFractionalSizeIsRefused() {
        openRfq();
        QuoteEncoder enc = quoteMsg("8").bidPx(100L, 0).offerPx(101L, 0);
        enc.bidSize(105L, 1);
        assertThat(quote(enc)).isNull();
        assertThat(rejections).containsExactly("QUOTE:" + VENUE_RFQ + ":8:BidSize 10.5 is not a whole number");
    }

    @Test
    @DisplayName("a quote price is checked for tick sign and limits like an order price")
    void aQuotePriceIsCheckedForTickSignAndLimitsLikeAnOrderPrice() {
        openRfq();
        assertThat(quote(quoteMsg("1").bidPx(100005L, 3).offerPx(101L, 0))).as("100.005, off the 0.01 tick")
                .isNull();
        assertThat(quote(quoteMsg("2").bidPx(100L, 0).offerPx(-1L, 0))).isNull();
        assertThat(quote(quoteMsg("3").bidPx(5L, 1).offerPx(101L, 0))).as("0.5, below 1.00").isNull();
        assertThat(quote(quoteMsg("4").bidPx(100L, 0).offerPx(2000L, 0))).as("above 1000.00").isNull();
        assertThat(rejections).containsExactly(
                "QUOTE:" + VENUE_RFQ + ":1:BidPx not a multiple of tick size",
                "QUOTE:" + VENUE_RFQ + ":2:OfferPx must not be negative",
                "QUOTE:" + VENUE_RFQ + ":3:BidPx below minimum",
                "QUOTE:" + VENUE_RFQ + ":4:OfferPx above maximum");
    }

    @Test
    @DisplayName("a good quote still passes")
    void aGoodQuoteStillPasses() {
        openRfq();
        RfqCommand cmd = quote(quoteMsg("5").bidPx(10001L, 2).offerPx(10101L, 2));
        assertThat(rejections).isEmpty();
        assertThat(Objects.requireNonNull(cmd).bidPrice()).isEqualTo(PriceScale.parse("100.01"));
    }

    @Test
    @DisplayName("a quote response with a bad price is rejected as an order")
    void aQuoteResponseWithABadPriceIsRejectedAsAnOrder() {
        openRfq();
        QuoteResponseEncoder enc = quoteResponse("6");
        enc.offerPx(1000001L, 4);
        assertThat(quoteResponse(enc)).isNull();
        QuoteResponseEncoder inexact = quoteResponse("6");
        inexact.offerPx(10000000001L, 10);
        assertThat(quoteResponse(inexact)).isNull();
        assertThat(rejections).containsExactly("ORDER:OfferPx not a multiple of tick size",
                "ORDER:OfferPx 1.0000000001 has more decimals than the venue's 9");
    }

    // --------------------------------------------------------------- helpers

    private @Nullable MatchingCommand newOrder(final NewOrderSingleEncoder enc, final long orderId) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateNewOrder(f.buffer(), f.offset(), f.length(),
                1, orderId, 0, "CLIENT1", 0, null, callback());
    }

    private static NewOrderSingleEncoder order(final String clOrdId, final long qty) {
        NewOrderSingleEncoder enc = new NewOrderSingleEncoder();
        enc.clOrdID(clOrdId);
        enc.handlInst('1');
        enc.instrument().symbol("AAPL");
        enc.side('1');
        enc.ordType('2');
        if (qty > 0) {
            enc.orderQtyData().orderQty(qty, 0);
        }
        enc.transactTime("20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII));
        return enc;
    }

    private void openRfq() {
        QuoteRequestEncoder enc = new QuoteRequestEncoder();
        enc.quoteReqID(QUOTE_REQ_ID);
        QuoteRequestEncoder.RelatedSymGroupEncoder group = enc.relatedSymGroup(1);
        group.instrument().symbol("AAPL");
        group.side('1');
        group.orderQtyData().orderQty(10L, 0);
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        // ADR 065: the engine gives the RFQ its id (R1, the first) and the poller reads it back.
        assertThat(new RfqEngineEcho(translator.rfqIds(), sessionRegistry).sent(translator.translateQuoteRequest(
                f.buffer(), f.offset(), f.length(), 1, 0, "CLIENT1", null, callback()))).isNotNull();
    }

    private static QuoteEncoder quoteMsg(final String quoteId) {
        QuoteEncoder enc = new QuoteEncoder();
        enc.quoteReqID(VENUE_RFQ);
        enc.quoteID(quoteId);
        enc.bidSize(10L, 0);
        enc.offerSize(10L, 0);
        return enc;
    }

    private @Nullable RfqCommand quote(final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuote(f.buffer(), f.offset(), f.length(), 2, 0, null, callback());
    }

    private static QuoteResponseEncoder quoteResponse(final String quoteId) {
        QuoteResponseEncoder enc = new QuoteResponseEncoder();
        enc.quoteRespID("0");
        enc.quoteReqID(QUOTE_REQ_ID);
        enc.quoteID(quoteId);
        enc.quoteRespType(1);
        return enc;
    }

    private @Nullable RfqCommand quoteResponse(final Encoder enc) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(enc);
        return translator.translateQuoteResponse(f.buffer(), f.offset(), f.length(), 1, 0, null, callback());
    }

    private ArtioFixTranslator.RejectionCallback callback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }

            @Override
            public void rejectOrderWithReason(final long orderId, final int ordRejReason, final String reason) {
                codes.add(ordRejReason);
                rejections.add("ORDER:" + reason);
            }

            @Override
            public void rejectCancel(final String reason) {
                rejections.add("CANCEL:" + reason);
            }

            @Override
            public void rejectCancel(final int cxlRejReason, final @Nullable MutableOrderContext order,
                                     final String reason) {
                rejections.add("CANCEL:" + cxlRejReason + ":" + reason);
            }

            @Override
            public void rejectQuote(final String quoteReqId, final @Nullable String quoteId, final int quoteStatus,
                                    final String reason) {
                rejections.add("QUOTE:" + quoteReqId + ":" + quoteId + ":" + reason);
            }
        };
    }

    /// Notes the price of each order it is asked to build; the command itself is never read.
    private final class PriceCapturingFactory implements ArtioFixTranslator.MatchingCommandFactory {
        private final MatchingCommand built = mock(MatchingCommand.class);

        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            acceptedPrice = price;
            return built;
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return built;
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            acceptedPrice = price;
            return built;
        }
    }
}
