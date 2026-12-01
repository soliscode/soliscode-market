/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelReplaceRequestEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelRequestEncoder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of `FIXTranslatorSuspendTest` exercising [ArtioFixTranslator] —
/// Artio-native message construction (T-0131 closure, zero-QFJ).
@Tag("unit")
class ArtioFixTranslatorSuspendTest {

    private static final byte[] STUB_TRANSACT_TIME =
            "20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII);

    private OrderContextStore orderContextStore;
    private ArtioFixTranslator translator;
    private List<String> rejections;
    private List<Long> orderSuspendedCallbacks;
    private List<Long> suspendedCancelCallbacks;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membershipService.applyAccountCreated(
                new Account(1, 1, "ACCT1", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);

        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(
                sessionRegistry.get("MARKET", "CLIENT1")));

        orderContextStore = new OrderContextStore();

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);

        BestPriceCache bestPriceCache = new BestPriceCache(16);
        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), bestPriceCache,
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(), membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        MarketFeatureSet featureSet = new MarketFeatureSet(
                EnumSet.of(OrderTypeFeature.LIMIT, OrderTypeFeature.MARKET),
                EnumSet.of(TifFeature.DAY, TifFeature.IOC, TifFeature.FOK),
                EnumSet.of(SideFeature.BUY, SideFeature.SELL),
                EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.of(ExecInstFeature.SUSPEND, ExecInstFeature.PDI),
                EnumSet.noneOf(MassOpFeature.class),
                EnumSet.noneOf(QuoteFeature.class),
                EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));

        translator = new ArtioFixTranslator(instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, new ArtioStubMatchingCommandFactory(),
                featureSet);

        rejections = new ArrayList<>();
        orderSuspendedCallbacks = new ArrayList<>();
        suspendedCancelCallbacks = new ArrayList<>();
    }

    private MatchingCommand callNewOrder(final Encoder nos, final long orderId) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(nos);
        return translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, orderId, 1, "CLIENT1", 0, null, rejectCallback());
    }

    private MatchingCommand callCancel(final Encoder ocr) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(ocr);
        return translator.translateCancel(f.buffer(), f.offset(), f.length(), 1, "CLIENT1", null, rejectCallback());
    }

    private MatchingCommand callCancelReplace(final Encoder ocrr) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(ocrr);
        return translator.translateCancelReplace(
                f.buffer(), f.offset(), f.length(),
                1, 1, "CLIENT1", 0, null, rejectCallback());
    }

    @Test
    @DisplayName("new order with suspend parks and fires callback")
    void newOrderWithSuspendParksAndFiresCallback() {
        NewOrderSingleEncoder nos = buildLimitNos("S-001", '1', 100L, "100");
        nos.execInst("S");

        MatchingCommand cmd = callNewOrder(nos, 1L);

        assertThat(cmd).isNull();
        assertThat(rejections).isEmpty();
        assertThat(orderSuspendedCallbacks).containsExactly(1L);

        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(1L));
        assertThat(ctx.isSuspended()).isTrue();
        assertThat(ctx.leavesQty()).isEqualTo(100L);
    }

    @Test
    @DisplayName("cancel on suspended order fires suspended cancel callback")
    void cancelOnSuspendedOrderFiresSuspendedCancelCallback() {
        NewOrderSingleEncoder nos = buildLimitNos("S-002", '1', 100L, "100");
        nos.execInst("S");
        callNewOrder(nos, 2L);
        assertThat(orderSuspendedCallbacks).containsExactly(2L);

        OrderCancelRequestEncoder ocr = buildCancel("CXL-002", "S-002");
        MatchingCommand cmd = callCancel(ocr);

        assertThat(cmd).isNull();
        assertThat(rejections).isEmpty();
        assertThat(suspendedCancelCallbacks).containsExactly(2L);
    }

    @Test
    @DisplayName("cancel replace on suspended order rejected")
    void cancelReplaceOnSuspendedOrderRejected() {
        NewOrderSingleEncoder nos = buildLimitNos("S-003", '1', 100L, "100");
        nos.execInst("S");
        callNewOrder(nos, 3L);

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("RPL-003", "S-003", 200L, "100");
        MatchingCommand cmd = callCancelReplace(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections)
                .hasSize(1)
                .first().asString().contains("Cannot replace suspended order");
    }

    @Test
    @DisplayName("new order without suspend does not fire callback")
    void newOrderWithoutSuspendDoesNotFireCallback() {
        NewOrderSingleEncoder nos = buildLimitNos("N-001", '1', 100L, "100");

        MatchingCommand cmd = callNewOrder(nos, 4L);

        assertThat(orderSuspendedCallbacks).isEmpty();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(4L));
        assertThat(ctx.isSuspended()).isFalse();
        assertThat(cmd).isNull();
    }

    private ArtioFixTranslator.RejectionCallback rejectCallback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override public void rejectOrder(final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override public void rejectOrderWithReason(final long orderId,
                                                        final int code, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override public void rejectCancel(final String reason) {
                rejections.add("CANCEL:" + reason);
            }
            @Override public void onOrderSuspended(final MutableOrderContext ctx) {
                orderSuspendedCallbacks.add(ctx.orderId());
            }
            @Override public void onSuspendedCancel(final MutableOrderContext ctx) {
                suspendedCancelCallbacks.add(ctx.orderId());
            }
        };
    }

    private static NewOrderSingleEncoder buildLimitNos(final String clOrdId, final char side,
                                                        final long qty, final String price) {
        NewOrderSingleEncoder enc = new NewOrderSingleEncoder();
        enc.clOrdID(clOrdId);
        enc.handlInst('1');
        enc.instrument().symbol("AAPL");
        enc.side(side);
        enc.ordType('2');
        enc.timeInForce('0');
        enc.orderQtyData().orderQty(qty, 0);
        enc.price(Long.parseLong(price), 0);
        enc.transactTime(STUB_TRANSACT_TIME);
        return enc;
    }

    private static OrderCancelRequestEncoder buildCancel(final String clOrdId, final String origClOrdId) {
        OrderCancelRequestEncoder enc = new OrderCancelRequestEncoder();
        enc.clOrdID(clOrdId);
        enc.origClOrdID(origClOrdId);
        enc.instrument().symbol("AAPL");
        enc.side('1');
        enc.transactTime(STUB_TRANSACT_TIME);
        return enc;
    }

    private static OrderCancelReplaceRequestEncoder buildCancelReplace(final String clOrdId,
                                                                        final String origClOrdId,
                                                                        final long qty,
                                                                        final String price) {
        OrderCancelReplaceRequestEncoder enc = new OrderCancelReplaceRequestEncoder();
        enc.clOrdID(clOrdId);
        enc.origClOrdID(origClOrdId);
        enc.handlInst('1');
        enc.instrument().symbol("AAPL");
        enc.side('1');
        enc.ordType('2');
        enc.timeInForce('0');
        enc.orderQtyData().orderQty(qty, 0);
        enc.price(Long.parseLong(price), 0);
        enc.transactTime(STUB_TRANSACT_TIME);
        return enc;
    }
}
