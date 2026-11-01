package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.ExecInstFlags;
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

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of `FIXTranslatorExecInstTest` exercising [ArtioFixTranslator] —
/// Artio-native message construction (T-0131 closure, zero-QFJ).
@Tag("unit")
class ArtioFixTranslatorExecInstTest {

    private static final byte[] STUB_TRANSACT_TIME =
            "20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII);

    private OrderContextStore orderContextStore;
    private ArtioFixTranslator translator;
    private BestPriceCache bestPriceCache;
    private List<String> rejections;
    private InMemoryInstrumentService instrumentService;
    private InMemoryMembershipService membershipService;
    private SessionRegistry sessionRegistry;
    private PreTradeValidator preTradeValidator;
    private MarketFeatureSet featureSet;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membershipService.applyAccountCreated(
                new Account(1, 1, "ACCT1", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);

        sessionRegistry = new SessionRegistry();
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

        bestPriceCache = new BestPriceCache(16);

        preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), bestPriceCache,
                msm, tc, sessionRegistry,
                new KillSwitchRegistry(), membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        featureSet = new MarketFeatureSet(
                EnumSet.of(OrderTypeFeature.LIMIT, OrderTypeFeature.MARKET),
                EnumSet.of(TifFeature.DAY, TifFeature.IOC, TifFeature.FOK),
                EnumSet.of(SideFeature.BUY, SideFeature.SELL),
                EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.of(ExecInstFeature.PDI, ExecInstFeature.DNI, ExecInstFeature.DNR,
                        ExecInstFeature.CINB),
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
    }

    private void useCancelReplacePolicy(final ExecInstCancelReplacePolicy policy) {
        translator = new ArtioFixTranslator(instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, new ArtioStubMatchingCommandFactory(),
                featureSet, policy);
    }

    private MatchingCommand callNewOrder(final Encoder nos, final long orderId) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(nos);
        return translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, orderId, 1, "CLIENT1", 0, null, rejectCallback());
    }

    private MatchingCommand callCancelReplace(final Encoder ocrr) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(ocrr);
        return translator.translateCancelReplace(
                f.buffer(), f.offset(), f.length(),
                1, 1, "CLIENT1", 0, null, rejectCallback());
    }

    @Test
    void unsupportedFlag_rejectsWithCatalogText() {
        NewOrderSingleEncoder nos = buildLimitNos("C-001", '1', 100L, "10");
        nos.execInst("G");

        MatchingCommand cmd = callNewOrder(nos, 1L);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("ORDER:");
    }

    @Test
    void unrecognisedFlag_rejectsAsUnsupported() {
        NewOrderSingleEncoder nos = buildLimitNos("C-002", '1', 100L, "10");
        nos.execInst("Z");

        MatchingCommand cmd = callNewOrder(nos, 2L);

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("Unsupported ExecInst flag");
    }

    @Test
    void pdiBuy_atOrAboveBestAsk_rejected() {
        bestPriceCache.update(1, PriceScale.parse("9.9"), PriceScale.parse("10"));

        NewOrderSingleEncoder nos = buildLimitNos("C-003", '1', 100L, "10");
        nos.execInst("6");

        MatchingCommand cmd = callNewOrder(nos, 3L);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("PDI buy would aggress");
    }

    @Test
    void pdiBuy_belowBestAsk_accepted() {
        bestPriceCache.update(1, PriceScale.parse("9.9"), PriceScale.parse("10"));

        // Price 9.99 — below best ask of 10.00.
        NewOrderSingleEncoder nos = buildLimitNosAtScaledPrice("C-004", '1', 100L, 999L, 2);
        nos.execInst("6");

        callNewOrder(nos, 4L);

        assertThat(rejections).isEmpty();
        assertThat(orderContextStore.get(4L)).isNotNull();
        assertThat(Objects.requireNonNull(orderContextStore.get(4L)).execInst())
                .isEqualTo(ExecInstFlags.PDI);
    }

    @Test
    void pdiMarketOrder_alwaysRejected() {
        NewOrderSingleEncoder nos = buildMarketNos("C-005", '1', 100L);
        nos.execInst("6");

        MatchingCommand cmd = callNewOrder(nos, 5L);

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("PDI ExecInst incompatible");
    }

    @Test
    void dniReplace_qtyIncrease_rejected() {
        seedOrder(10L, "ORIG-1", "AAPL", 100L, ExecInstFlags.DNI);

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("REP-1", "ORIG-1", 200L, "10");

        MatchingCommand cmd = callCancelReplace(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("DNI: quantity may not increase");
    }

    @Test
    void dniReplace_qtyEqualOrLower_accepted() {
        seedOrder(11L, "ORIG-2", "AAPL", 100L, ExecInstFlags.DNI);

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("REP-2", "ORIG-2", 50L, "10");

        callCancelReplace(ocrr);

        assertThat(rejections).isEmpty();
    }

    @Test
    void dnrReplace_qtyDecrease_rejected() {
        seedOrder(12L, "ORIG-3", "AAPL", 100L, ExecInstFlags.DNR);

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("REP-3", "ORIG-3", 50L, "10");

        MatchingCommand cmd = callCancelReplace(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("DNR: quantity may not reduce");
    }

    @Test
    void cancelReplace_execInstChanged_rejected() {
        seedOrder(13L, "ORIG-4", "AAPL", 100L, ExecInstFlags.DNI);

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("REP-4", "ORIG-4", 100L, "10");
        ocrr.execInst("E F");

        MatchingCommand cmd = callCancelReplace(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("ExecInst may not be changed");
    }

    @Test
    void allowChange_replacesRestingExecInst() {
        useCancelReplacePolicy(ExecInstCancelReplacePolicy.ALLOW_CHANGE);
        seedOrder(20L, "ORIG-A", "AAPL", 100L, ExecInstFlags.DNI);

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("REP-A", "ORIG-A", 100L, "10");
        ocrr.execInst("F");

        callCancelReplace(ocrr);

        assertThat(rejections).isEmpty();
        assertThat(Objects.requireNonNull(orderContextStore.get(20L)).execInst())
                .isEqualTo(ExecInstFlags.DNR);
    }

    /// T-0346: an order that takes CINB on a replace is one the CINB monitor watches, though it
    /// was entered without it.
    @Test
    void allowChange_addingCinb_theOrderIsCancelledWhenNoLongerAtTheBest() {
        useCancelReplacePolicy(ExecInstCancelReplacePolicy.ALLOW_CHANGE);
        seedOrder(23L, "ORIG-D", "AAPL", 100L, ExecInstFlags.NONE);
        List<Long> cancelled = new ArrayList<>();
        BestPriceCache cache = new BestPriceCache(4);
        cache.setListener(new CinbBestPriceMonitor(orderContextStore, (s, i, o) -> cancelled.add(o)));

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("REP-D", "ORIG-D", 100L, "10");
        ocrr.execInst("d");
        callCancelReplace(ocrr);
        assertThat(rejections).isEmpty();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(23L));
        // matching confirms the replace
        ctx.setPendingReplace(false);
        ctx.clearPendingRequest();

        cache.update(1, 11L * PriceScale.UNIT, 0L); // a better bid: the buy is no longer at the best

        assertThat(cancelled).containsExactly(23L);
    }

    @Test
    void allowChange_disabledFlag_rejectedByCatalogGate() {
        useCancelReplacePolicy(ExecInstCancelReplacePolicy.ALLOW_CHANGE);
        seedOrder(21L, "ORIG-B", "AAPL", 100L, ExecInstFlags.DNI);

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("REP-B", "ORIG-B", 100L, "10");
        ocrr.execInst("G");

        callCancelReplace(ocrr);

        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("EXEC_INST.AON");
    }

    @Test
    void preserveOriginal_dropsInboundExecInst() {
        useCancelReplacePolicy(ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL);
        seedOrder(22L, "ORIG-C", "AAPL", 100L, ExecInstFlags.DNI);

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("REP-C", "ORIG-C", 100L, "10");
        ocrr.execInst("F");

        callCancelReplace(ocrr);

        assertThat(rejections).isEmpty();
        assertThat(Objects.requireNonNull(orderContextStore.get(22L)).execInst())
                .isEqualTo(ExecInstFlags.DNI);
    }

    @Test
    void rejectOnChange_isDefaultPolicy() {
        seedOrder(23L, "ORIG-D", "AAPL", 100L, ExecInstFlags.DNI);

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("REP-D", "ORIG-D", 100L, "10");
        ocrr.execInst("F");

        callCancelReplace(ocrr);

        assertThat(rejections.get(0)).contains("ExecInst may not be changed");
    }

    @Test
    void cancelReplace_execInstSameAsResting_accepted() {
        seedOrder(14L, "ORIG-5", "AAPL", 100L, ExecInstFlags.DNI);

        OrderCancelReplaceRequestEncoder ocrr = buildCancelReplace("REP-5", "ORIG-5", 100L, "10");
        ocrr.execInst("E");

        callCancelReplace(ocrr);

        assertThat(rejections).isEmpty();
    }

    private ArtioFixTranslator.RejectionCallback rejectCallback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override
            public void rejectOrderWithReason(final long orderId, final int code, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override
            public void rejectCancel(final String reason) {
                rejections.add("CANCEL:" + reason);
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

    private static NewOrderSingleEncoder buildLimitNosAtScaledPrice(final String clOrdId, final char side,
                                                                     final long qty,
                                                                     final long priceValue, final int priceScale) {
        NewOrderSingleEncoder enc = new NewOrderSingleEncoder();
        enc.clOrdID(clOrdId);
        enc.handlInst('1');
        enc.instrument().symbol("AAPL");
        enc.side(side);
        enc.ordType('2');
        enc.timeInForce('0');
        enc.orderQtyData().orderQty(qty, 0);
        enc.price(priceValue, priceScale);
        enc.transactTime(STUB_TRANSACT_TIME);
        return enc;
    }

    private static NewOrderSingleEncoder buildMarketNos(final String clOrdId, final char side, final long qty) {
        NewOrderSingleEncoder enc = new NewOrderSingleEncoder();
        enc.clOrdID(clOrdId);
        enc.handlInst('1');
        enc.instrument().symbol("AAPL");
        enc.side(side);
        enc.ordType('1');
        enc.timeInForce('0');
        enc.orderQtyData().orderQty(qty, 0);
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

    private void seedOrder(final long orderId, final String clOrdId, final String symbol, final long qty,
                           final int execInst) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 1,
                0, 0, 0,
                10L * PriceScale.UNIT, qty, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, execInst);
        MutableOrderContext ctx = new MutableOrderContext(immutable, symbol, "ACCT1");
        orderContextStore.put(ctx);
    }
}
