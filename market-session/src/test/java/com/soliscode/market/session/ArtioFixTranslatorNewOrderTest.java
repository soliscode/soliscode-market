/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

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
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelRequestEncoder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of `FIXTranslatorNewOrderTest` exercising [ArtioFixTranslator] —
/// Artio-native message construction (T-0131 closure, zero-QFJ).
@Tag("unit")
class ArtioFixTranslatorNewOrderTest {

    private static final java.time.ZoneId NEW_YORK = java.time.ZoneId.of("America/New_York");

    private InMemoryInstrumentService instrumentService;
    private OrderContextStore orderContextStore;
    private ArtioFixTranslator translator;
    @SuppressWarnings("NullAway")
    private StubMatchingCommandFactory commandFactory;
    private List<String> rejections;
    private PreTradeValidator preTradeValidator;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L),
                Principal.SYSTEM);
        membershipService.applyAccountCreated(
                new Account(1, 1, "ACCT1", false,
                        0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);

        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("MARKET", "CLIENT1")));

        orderContextStore = new OrderContextStore();

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);
        tc.setState(2, TradingState.CONTINUOUS);

        preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(),
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        commandFactory = new StubMatchingCommandFactory();
        translator = new ArtioFixTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, commandFactory);

        rejections = new ArrayList<>();
    }

    private ArtioOutboundTestSupport.EncodedFrame encode(final Encoder enc) {
        return ArtioOutboundTestSupport.encode(enc);
    }

    @Test
    @DisplayName("translate new order happy path returns matching command")
    void translateNewOrderHappyPathReturnsMatchingCommand() {
        NewOrderSingleEncoder nos = buildNos("C-001", "AAPL", '1', '2', 100L, "10");

        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);
        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 1L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(rejections).isEmpty();
        assertThat(cmd.side()).isEqualTo(0);
        assertThat(cmd.quantity()).isEqualTo(100L);
        assertThat(cmd.instrumentId()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-RL-51: an order released from the throttle's queue was received when it arrived")
    void releasedOrderKeepsItsArrivalAsItsTimeOfReceipt() {
        NewOrderSingleEncoder nos = buildNos("C-REL", "AAPL", '1', '2', 100L, "10");
        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);
        SessionRateLimitContext rl = RateLimitTestContexts.withTokens(1.0, 0.0);
        long arrival = System.nanoTime() - 5_000_000_000L;
        rl.beginRelease(f.length(), arrival);
        Objects.requireNonNull(translator.translateNewOrder(f.buffer(), f.offset(), f.length(),
                1, 9L, 0, "CLIENT1", 0, rl, rejectCallback()));
        rl.endRelease();
        assertThat(rejections).as("passes step 11 without a token").isEmpty();
        assertThat(Objects.requireNonNull(orderContextStore.get(9L)).receiptTimestampNs()).isEqualTo(arrival);
    }

    @Test
    @DisplayName("a throttled order is not answered by the translator, and leaves no order context")
    void throttledOrderIsLeftToTheSessionLayer() {
        NewOrderSingleEncoder nos = buildNos("C-THR", "AAPL", '1', '2', 100L, "10");
        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);
        SessionRateLimitContext rl = RateLimitTestContexts.withTokens(1.0, 0.0);
        rl.beginMessage(f.length());
        assertThat(translator.translateNewOrder(f.buffer(), f.offset(), f.length(),
                1, 10L, 0, "CLIENT1", 0, rl, rejectCallback())).isNull();
        assertThat(rejections).isEmpty();
        assertThat(rl.outcome()).isEqualTo(SessionRateLimitContext.Outcome.REJECTED);
        assertThat(orderContextStore.isClOrdIdUsed("C-THR")).isFalse();
    }

    @Test
    @DisplayName("translate new order unknown symbol rejects order")
    void translateNewOrderUnknownSymbolRejectsOrder() {
        NewOrderSingleEncoder nos = buildNos("C-002", "ZZZZ", '1', '2', 100L, "10");

        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);
        MatchingCommand cmd = translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 2L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown symbol");
    }

    // ------------------------------------------------------------------
    // Feature 041 RD-4: naming the instrument by SecurityID
    // ------------------------------------------------------------------

    private void treasury() {
        instrumentService.applyInstrumentCreated(new Instrument(2, "UST10Y", 1, 0, 0, 1, 0, TradingMode.ORDER,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0, InstrumentConfigOverrides.NONE,
                new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP, null, null, null, "USD")),
                Principal.SYSTEM);
    }

    private @Nullable MatchingCommand order(final long orderId, final @Nullable String symbol,
            final @Nullable String securityId, final @Nullable String source) {
        NewOrderSingleEncoder enc = new NewOrderSingleEncoder();
        enc.clOrdID("C-SID-" + orderId);
        enc.handlInst('1');
        if (symbol != null) {
            enc.instrument().symbol(symbol);
        }
        if (securityId != null) {
            enc.instrument().securityID(securityId);
        }
        if (source != null) {
            enc.instrument().securityIDSource(source);
        }
        enc.side('1');
        enc.ordType('2');
        enc.orderQtyData().orderQty(100, 0);
        enc.price(10, 0);
        enc.transactTime("20260101-00:00:00.000".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        ArtioOutboundTestSupport.EncodedFrame f = encode(enc);
        return translator.translateNewOrder(f.buffer(), f.offset(), f.length(), 1, orderId, 0, "CLIENT1", 0, null,
                rejectCallback());
    }

    @Test
    @DisplayName("an order naming the instrument by security id alone is accepted and its context has the symbol")
    void anOrderNamingTheInstrumentBySecurityIdAloneIsAcceptedAndItsContextHasTheSymbol() {
        treasury();
        MatchingCommand cmd = Objects.requireNonNull(order(30L, null, "91282CJL6", "1"));
        assertThat(rejections).isEmpty();
        assertThat(cmd.instrumentId()).isEqualTo(2);
        assertThat(Objects.requireNonNull(orderContextStore.get(30L)).symbol()).isEqualTo("UST10Y");
    }

    @Test
    @DisplayName("an order naming both is accepted when they agree")
    void anOrderNamingBothIsAcceptedWhenTheyAgree() {
        treasury();
        assertThat(order(31L, "UST10Y", "91282CJL6", "1")).isNotNull();
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("an unknown mismatched or half given security id is rejected with the reason")
    void anUnknownMismatchedOrHalfGivenSecurityIdIsRejectedWithTheReason() {
        treasury();
        assertThat(order(32L, null, "912810TM0", "1")).isNull();
        assertThat(order(33L, "AAPL", "91282CJL6", "1")).isNull();
        assertThat(order(34L, null, "91282CJL6", null)).isNull();
        assertThat(order(35L, null, null, "1")).isNull();
        assertThat(order(36L, null, "91282CJL6", "Z")).isNull();
        assertThat(order(37L, null, null, null)).isNull();
        assertThat(rejections).containsExactly(
                "ORDER:Unknown SecurityID 912810TM0 (SecurityIDSource 1)",
                "ORDER:SecurityID 91282CJL6 (SecurityIDSource 1) is not Symbol AAPL",
                "ORDER:SecurityID requires SecurityIDSource",
                "ORDER:SecurityIDSource requires SecurityID",
                "ORDER:Unsupported SecurityIDSource Z",
                "ORDER:Symbol required");
    }

    @Test
    @DisplayName("a cancel naming the orders instrument by security id is accepted and another instruments is a "
            + "mismatch")
    void aCancelNamingTheOrdersInstrumentBySecurityIdIsAcceptedAndAnotherInstrumentsIsAMismatch() {
        treasury();
        seedOrder(40L, "C-040", "UST10Y", 100L);
        OrderCancelRequestEncoder ocr = new OrderCancelRequestEncoder();
        ocr.clOrdID("C-040-X");
        ocr.origClOrdID("C-040");
        ocr.instrument().securityID("91282CJL6");
        ocr.instrument().securityIDSource("1");
        ocr.side('1');
        ocr.transactTime("20260101-00:00:00.000".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        ArtioOutboundTestSupport.EncodedFrame f = encode(ocr);
        assertThat(translator.translateCancel(f.buffer(), f.offset(), f.length(), 1, "CLIENT1", null,
                rejectCallback())).isNotNull();
        assertThat(rejections).isEmpty();

        seedOrder(41L, "C-041", "AAPL", 100L);
        ocr.clOrdID("C-041-X");
        ocr.origClOrdID("C-041");
        f = encode(ocr);
        assertThat(translator.translateCancel(f.buffer(), f.offset(), f.length(), 1, "CLIENT1", null,
                rejectCallback())).isNull();
        assertThat(rejections).containsExactly("CANCEL:Symbol mismatch");
    }

    @Test
    @DisplayName("translate new order handl inst not one rejects order")
    void translateNewOrderHandlInstNotOneRejectsOrder() {
        NewOrderSingleEncoder nos = buildNos("C-003", "AAPL", '1', '2', 100L, "10");
        nos.handlInst('2');

        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);
        MatchingCommand cmd = translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 3L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("HandlInst");
    }

    @Test
    @DisplayName("translate new order stop ioc rejects order")
    void translateNewOrderStopIocRejectsOrder() {
        NewOrderSingleEncoder nos = buildNosWithTif("C-004", "AAPL", '1', '3', '3', 0L, "10");
        nos.stopPx(95L, 1);

        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);
        MatchingCommand cmd = translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 4L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Stop orders may not be IOC or FOK");
    }

    @Test
    @DisplayName("translate new order stop fok rejects order")
    void translateNewOrderStopFokRejectsOrder() {
        NewOrderSingleEncoder nos = buildNosWithTif("C-005", "AAPL", '1', '3', '4', 0L, "10");
        nos.stopPx(95L, 1);

        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);
        MatchingCommand cmd = translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 5L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
    }

    @Test
    @DisplayName("translate new order duplicate cl ord id rejects order")
    void translateNewOrderDuplicateClOrdIdRejectsOrder() {
        NewOrderSingleEncoder nos1 = buildNos("C-006", "AAPL", '1', '2', 100L, "10");
        ArtioOutboundTestSupport.EncodedFrame f1 = encode(nos1);
        translator.translateNewOrder(f1.buffer(), f1.offset(), f1.length(),
                1, 6L, 0, "CLIENT1", 0, null, rejectCallback());
        rejections.clear();

        NewOrderSingleEncoder nos2 = buildNos("C-006", "AAPL", '1', '2', 50L, "10");
        ArtioOutboundTestSupport.EncodedFrame f2 = encode(nos2);
        MatchingCommand cmd = translator.translateNewOrder(
                f2.buffer(), f2.offset(), f2.length(),
                1, 7L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Duplicate ClOrdID");
    }

    @Test
    @DisplayName("translate new order sell side sets domain side to one")
    void translateNewOrderSellSideSetsDomainSideToOne() {
        NewOrderSingleEncoder nos = buildNos("C-007", "AAPL", '2', '2', 100L, "10");

        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);
        MatchingCommand cmd = Objects.requireNonNull(translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 8L, 0, "CLIENT1", 0, null, rejectCallback()));

        assertThat(cmd.side()).isEqualTo(1);
    }

    @Test
    @DisplayName("translate new order market order returns command")
    void translateNewOrderMarketOrderReturnsCommand() {
        NewOrderSingleEncoder nos = buildNos("C-008", "AAPL", '1', '1', 100L, null);

        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);
        MatchingCommand cmd = translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, 9L, 0, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNotNull();
    }

    @Test
    @DisplayName("translate cancel unknown orig cl ord id rejects cancel")
    void translateCancelUnknownOrigClOrdIdRejectsCancel() {
        OrderCancelRequestEncoder ocr = buildCancel("C-001", "C-UNKNOWN", "AAPL");

        ArtioOutboundTestSupport.EncodedFrame f = encode(ocr);
        MatchingCommand cmd = translator.translateCancel(
                f.buffer(), f.offset(), f.length(), 1, "CLIENT1", null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown OrigClOrdID");
    }

    @Test
    @DisplayName("translate cancel symbol mismatch rejects cancel")
    void translateCancelSymbolMismatchRejectsCancel() {
        seedOrder(10L, "C-010", "AAPL", 100L);

        OrderCancelRequestEncoder ocr = buildCancel("C-010-CANCEL", "C-010", "MSFT");
        ArtioOutboundTestSupport.EncodedFrame f = encode(ocr);
        MatchingCommand cmd = translator.translateCancel(
                f.buffer(), f.offset(), f.length(), 1, "CLIENT1", null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("Symbol mismatch");
    }

    @Test
    @DisplayName("translate cancel valid cancel returns command")
    void translateCancelValidCancelReturnsCommand() {
        seedOrder(11L, "C-011", "AAPL", 100L);

        OrderCancelRequestEncoder ocr = buildCancel("C-011-CANCEL", "C-011", "AAPL");
        ArtioOutboundTestSupport.EncodedFrame f = encode(ocr);
        MatchingCommand cmd = Objects.requireNonNull(translator.translateCancel(
                f.buffer(), f.offset(), f.length(), 1, "CLIENT1", null, rejectCallback()));

        assertThat(cmd.commandType()).isEqualTo(2);
        assertThat(cmd.orderId()).isEqualTo(11L);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    // ---- T-0230 / T-0236: a good-till-date order's expiry ----

    private @Nullable MatchingCommand translateGtd(final long orderId, final @Nullable String expireDate,
            final @Nullable String expireTime) {
        NewOrderSingleEncoder nos = buildNosWithTif("G-" + orderId, "AAPL", '1', '2', '6', 100L, "10");
        if (expireDate != null) {
            nos.expireDate(expireDate.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        if (expireTime != null) {
            nos.expireTime(expireTime.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);
        translator.setVenueZone(NEW_YORK);
        return translator.translateNewOrder(f.buffer(), f.offset(), f.length(),
                1, orderId, 0, "CLIENT1", 0, null, rejectCallback());
    }

    @Test
    @DisplayName("a good till date order expires at the end of its expire date in the venue zone")
    void aGoodTillDateOrderExpiresAtTheEndOfItsExpireDateInTheVenueZone() {
        assertThat(translateGtd(101L, "20990105", null)).isNotNull();

        assertThat(Objects.requireNonNull(orderContextStore.get(101L)).gtdExpireAt())
                .isEqualTo(java.time.LocalDate.of(2099, 1, 6).atStartOfDay(NEW_YORK).toInstant().toEpochMilli());
    }

    @Test
    @DisplayName("a good till date order expires at its expire time which wins over the date")
    void aGoodTillDateOrderExpiresAtItsExpireTimeWhichWinsOverTheDate() {
        assertThat(translateGtd(102L, "20990105", "20990103-14:30:00")).isNotNull();
        assertThat(translateGtd(103L, null, "20990103-14:30:00.250")).isNotNull();

        long at = java.time.Instant.parse("2099-01-03T14:30:00Z").toEpochMilli();
        assertThat(Objects.requireNonNull(orderContextStore.get(102L)).gtdExpireAt()).isEqualTo(at);
        assertThat(Objects.requireNonNull(orderContextStore.get(103L)).gtdExpireAt()).isEqualTo(at + 250);
    }

    @Test
    @DisplayName("a good till date order with no expiry a past one or an unreadable one is rejected")
    void aGoodTillDateOrderWithNoExpiryAPastOneOrAnUnreadableOneIsRejected() {
        assertThat(translateGtd(104L, null, null)).isNull();
        assertThat(translateGtd(105L, "20000105", null)).isNull();
        assertThat(translateGtd(106L, "2099-1-5", null)).isNull();
        assertThat(translateGtd(107L, null, "20990103 14:30:00")).isNull();

        assertThat(rejections).hasSize(4).allMatch(r -> r.contains("GTD expiry is in the past"));
        assertThat(orderContextStore.get(104L)).as("no context is kept for a rejected order").isNull();
    }

    @Test
    @DisplayName("a good till date order beyond max gtd days is rejected as an unsupported order characteristic")
    void aGoodTillDateOrderBeyondMaxGtdDaysIsRejectedAsAnUnsupportedOrderCharacteristic() {
        preTradeValidator.setMaxGtdDays(30, NEW_YORK);
        List<Integer> codes = new ArrayList<>();
        NewOrderSingleEncoder nos = buildNosWithTif("G-108", "AAPL", '1', '2', '6', 100L, "10");
        nos.expireDate("20990105".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        ArtioOutboundTestSupport.EncodedFrame f = encode(nos);

        MatchingCommand cmd = translator.translateNewOrder(f.buffer(), f.offset(), f.length(),
                1, 108L, 0, "CLIENT1", 0, null, new ArtioFixTranslator.RejectionCallback() {
                    @Override
                    public void rejectOrder(final long orderId, final String reason) {
                        rejections.add("ORDER:" + reason);
                    }
                    @Override
                    public void rejectOrderWithReason(final long orderId, final int ordRejReason,
                            final String reason) {
                        codes.add(ordRejReason);
                        rejections.add("ORDER:" + reason);
                    }
                    @Override
                    public void rejectCancel(final String reason) {
                        rejections.add("CANCEL:" + reason);
                    }
                });

        assertThat(cmd).isNull();
        assertThat(rejections).containsExactly("ORDER:GTD expiry exceeds max-gtd-days limit");
        assertThat(codes).containsExactly(11);
    }

    private ArtioFixTranslator.RejectionCallback rejectCallback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override
            public void rejectCancel(final String reason) {
                rejections.add("CANCEL:" + reason);
            }
        };
    }

    private static NewOrderSingleEncoder buildNos(final String clOrdId, final String symbol,
                                                   final char side, final char ordType,
                                                   final long qty, final @Nullable String price) {
        return buildNosWithTif(clOrdId, symbol, side, ordType, '\0', qty, price);
    }

    private static NewOrderSingleEncoder buildNosWithTif(final String clOrdId, final String symbol,
                                                          final char side, final char ordType,
                                                          final char tif, final long qty,
                                                          final @Nullable String price) {
        NewOrderSingleEncoder enc = new NewOrderSingleEncoder();
        enc.clOrdID(clOrdId);
        enc.handlInst('1');
        enc.instrument().symbol(symbol);
        enc.side(side);
        enc.ordType(ordType);
        if (tif != '\0') {
            enc.timeInForce(tif);
        }
        if (qty > 0) {
            enc.orderQtyData().orderQty(qty, 0);
        }
        if (price != null) {
            enc.price(Long.parseLong(price), 0);
        }
        // TransactTime is required by the strict encoder; the translator
        // under test reads it via OtfParser but the field's presence is
        // what matters, not the value.
        enc.transactTime("20260101-00:00:00.000".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return enc;
    }

    private static OrderCancelRequestEncoder buildCancel(final String clOrdId, final String origClOrdId,
                                                          final String symbol) {
        OrderCancelRequestEncoder enc = new OrderCancelRequestEncoder();
        enc.clOrdID(clOrdId);
        enc.origClOrdID(origClOrdId);
        enc.instrument().symbol(symbol);
        enc.side('1');
        enc.transactTime("20260101-00:00:00.000".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return enc;
    }

    private void seedOrder(final long orderId, final String clOrdId, final String symbol, final long qty) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 1,
                0, 0, 0, 10_000L, qty, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, symbol, null);
        orderContextStore.put(ctx);
    }

    private static final class StubMatchingCommandFactory
            implements ArtioFixTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            return cmd(1, sessionId, instrumentId, orderId, side, orderType, price, qty);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return cmd(2, sessionId, instrumentId, orderId, 0, 0, 0, 0);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            return cmd(3, sessionId, instrumentId, orderId, side, orderType, price, qty);
        }

        private MatchingCommand cmd(final int type, final int sid, final int instrId, final long ordId,
                                     final int side, final int ot, final long price, final long qty) {
            return new MatchingCommand() {
                @Override public int commandType()          { return type; }
                @Override public int sessionId()            { return sid; }
                @Override public int instrumentId()         { return instrId; }
                @Override public long orderId()             { return ordId; }
                @Override public int side()                 { return side; }
                @Override public int orderType()            { return ot; }
                @Override public int accountId()            { return 0; }
                @Override public int firmId()               { return 0; }
                @Override public long price()               { return price; }
                @Override public long stopPrice()           { return 0; }
                @Override public long quantity()            { return qty; }
                @Override public long displayQuantity()     { return 0; }
                @Override public long minQuantity()         { return 0; }
                @Override public long receiptTimestampNs()  { return 0; }
                @Override public String clOrdId()           { return ""; }
            };
        }
    }
}
