package com.soliscode.market.session;

import java.math.BigDecimal;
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
import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderContext;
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

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.ExecInst;
import quickfix.field.MsgType;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.Symbol;
import quickfix.field.TimeInForce;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for ExecInst (FIX tag 18) handling in `FIXTranslator` (T-0028):
/// catalog gate, PDI session-side enforcement, DNI/DNR cancel/replace
/// constraints, and ExecInst preservation on `OrderCancelReplaceRequest (35=G)`.
@Tag("unit")
class FIXTranslatorExecInstTest {

    private OrderContextStore orderContextStore;
    private FIXTranslator translator;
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

        // Feature set with PDI/DNI/DNR enabled (matches T-0028 catalog flip).
        featureSet = new MarketFeatureSet(
                EnumSet.of(OrderTypeFeature.LIMIT, OrderTypeFeature.MARKET),
                EnumSet.of(TifFeature.DAY, TifFeature.IOC, TifFeature.FOK),
                EnumSet.of(SideFeature.BUY, SideFeature.SELL),
                EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.of(ExecInstFeature.PDI, ExecInstFeature.DNI, ExecInstFeature.DNR),
                EnumSet.noneOf(MassOpFeature.class),
                EnumSet.noneOf(QuoteFeature.class),
                EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));

        translator = new FIXTranslator(instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, new StubMatchingCommandFactory(),
                featureSet);

        rejections = new ArrayList<>();
    }

    /// Rebuilds the translator with the given T-0043 cancel/replace policy.
    private void useCancelReplacePolicy(final ExecInstCancelReplacePolicy policy) {
        translator = new FIXTranslator(instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, new StubMatchingCommandFactory(),
                featureSet, policy);
    }

    @Test
    void unsupportedFlag_rejectsWithCatalogText() throws Exception {
        // AON ('G') is not in the enabled set — catalog gate must reject
        Message nos = buildLimitNos("C-001", 1 /*Buy*/, 100.0, 10.0);
        nos.setString(ExecInst.FIELD, "G");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 1L, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("ORDER:");
    }

    @Test
    void unrecognisedFlag_rejectsAsUnsupported() throws Exception {
        Message nos = buildLimitNos("C-002", 1, 100.0, 10.0);
        nos.setString(ExecInst.FIELD, "Z");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 2L, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("Unsupported ExecInst flag");
    }

    @Test
    void pdiBuy_atOrAboveBestAsk_rejected() throws Exception {
        // bestAsk = 10.00 — buy at 10.00 with PDI must be rejected
        bestPriceCache.update(1, /*bestBid*/ 99_000L, /*bestAsk*/ 100_000L);

        Message nos = buildLimitNos("C-003", 1 /*Buy*/, 100.0, 10.00);
        nos.setString(ExecInst.FIELD, "6");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 3L, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("PDI buy would aggress");
    }

    @Test
    void pdiBuy_belowBestAsk_accepted() throws Exception {
        bestPriceCache.update(1, 99_000L, 100_000L);

        // bestAsk = 10.00; buy at 9.99 with PDI does not aggress
        Message nos = buildLimitNos("C-004", 1, 100.0, 9.99);
        nos.setString(ExecInst.FIELD, "6");

        translator.translateNewOrder(
                nos, 1, 4L, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(rejections).isEmpty();
        // ExecInst was parsed and stored
        assertThat(orderContextStore.get(4L)).isNotNull();
        assertThat(Objects.requireNonNull(orderContextStore.get(4L)).execInst())
                .isEqualTo(ExecInstFlags.PDI);
    }

    @Test
    void pdiMarketOrder_alwaysRejected() throws Exception {
        Message nos = buildMarketNos("C-005", 1, 100.0);
        nos.setString(ExecInst.FIELD, "6");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 5L, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("PDI ExecInst incompatible");
    }

    @Test
    void dniReplace_qtyIncrease_rejected() throws Exception {
        // Seed a resting order with DNI flag, qty=100
        seedOrder(10L, "ORIG-1", "AAPL", 100L,
                ExecInstFlags.DNI);

        // Cancel/replace at qty=200 must be rejected
        Message ocrr = buildCancelReplace("REP-1", "ORIG-1", 200.0, 10.0);

        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, 1, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("DNI: quantity may not increase");
    }

    @Test
    void dniReplace_qtyEqualOrLower_accepted() throws Exception {
        seedOrder(11L, "ORIG-2", "AAPL", 100L,
                ExecInstFlags.DNI);

        Message ocrr = buildCancelReplace("REP-2", "ORIG-2", 50.0, 10.0);

        translator.translateCancelReplace(ocrr, 1, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(rejections).isEmpty();
    }

    @Test
    void dnrReplace_qtyDecrease_rejected() throws Exception {
        seedOrder(12L, "ORIG-3", "AAPL", 100L,
                ExecInstFlags.DNR);

        Message ocrr = buildCancelReplace("REP-3", "ORIG-3", 50.0, 10.0);

        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, 1, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("DNR: quantity may not reduce");
    }

    @Test
    void cancelReplace_execInstChanged_rejected() throws Exception {
        // Original has DNI; replacement attempts to add DNR — reject
        seedOrder(13L, "ORIG-4", "AAPL", 100L,
                ExecInstFlags.DNI);

        Message ocrr = buildCancelReplace("REP-4", "ORIG-4", 100.0, 10.0);
        ocrr.setString(ExecInst.FIELD, "E F");

        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, 1, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections.get(0)).contains("ExecInst may not be changed");
    }

    // ----------------------------------------------------------------
    // T-0043: cancel-replace-policy branches
    // ----------------------------------------------------------------

    @Test
    void allowChange_replacesRestingExecInst() throws Exception {
        useCancelReplacePolicy(ExecInstCancelReplacePolicy.ALLOW_CHANGE);
        seedOrder(20L, "ORIG-A", "AAPL", 100L,
                ExecInstFlags.DNI);

        Message ocrr = buildCancelReplace("REP-A", "ORIG-A", 100.0, 10.0);
        ocrr.setString(ExecInst.FIELD, "F"); // DNR

        translator.translateCancelReplace(ocrr, 1, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(rejections).isEmpty();
        // Resting order's view of execInst now reflects the replacement.
        assertThat(Objects.requireNonNull(orderContextStore.get(20L)).execInst())
                .isEqualTo(ExecInstFlags.DNR);
    }

    @Test
    void allowChange_disabledFlag_rejectedByCatalogGate() throws Exception {
        useCancelReplacePolicy(ExecInstCancelReplacePolicy.ALLOW_CHANGE);
        // featureSet enables PDI/DNI/DNR but not AON; replacing into AON ('G') must reject.
        seedOrder(21L, "ORIG-B", "AAPL", 100L,
                ExecInstFlags.DNI);

        Message ocrr = buildCancelReplace("REP-B", "ORIG-B", 100.0, 10.0);
        ocrr.setString(ExecInst.FIELD, "G");

        translator.translateCancelReplace(ocrr, 1, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("EXEC_INST.AON");
    }

    @Test
    void preserveOriginal_dropsInboundExecInst() throws Exception {
        useCancelReplacePolicy(ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL);
        seedOrder(22L, "ORIG-C", "AAPL", 100L,
                ExecInstFlags.DNI);

        Message ocrr = buildCancelReplace("REP-C", "ORIG-C", 100.0, 10.0);
        ocrr.setString(ExecInst.FIELD, "F"); // DNR — under PRESERVE_ORIGINAL: silently dropped

        translator.translateCancelReplace(ocrr, 1, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(rejections).isEmpty();
        // Resting order's mask remains the original DNI.
        assertThat(Objects.requireNonNull(orderContextStore.get(22L)).execInst())
                .isEqualTo(ExecInstFlags.DNI);
    }

    @Test
    void rejectOnChange_isDefaultPolicy() throws Exception {
        // Default ctor (no explicit policy) must behave like REJECT_ON_CHANGE.
        seedOrder(23L, "ORIG-D", "AAPL", 100L,
                ExecInstFlags.DNI);

        Message ocrr = buildCancelReplace("REP-D", "ORIG-D", 100.0, 10.0);
        ocrr.setString(ExecInst.FIELD, "F");

        translator.translateCancelReplace(ocrr, 1, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(rejections.get(0)).contains("ExecInst may not be changed");
    }

    @Test
    void cancelReplace_execInstSameAsResting_accepted() throws Exception {
        seedOrder(14L, "ORIG-5", "AAPL", 100L,
                ExecInstFlags.DNI);

        Message ocrr = buildCancelReplace("REP-5", "ORIG-5", 100.0, 10.0);
        ocrr.setString(ExecInst.FIELD, "E");

        translator.translateCancelReplace(ocrr, 1, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(rejections).isEmpty();
    }

    // -----------------------------------------------------------------
    // helpers
    // -----------------------------------------------------------------

    private FIXTranslator.RejectionCallback rejectCallback() {
        return new FIXTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final Message original, final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override
            public void rejectOrderWithReason(final Message original, final long orderId,
                                               final int code, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override
            public void rejectCancel(final Message original, final String reason) {
                rejections.add("CANCEL:" + reason);
            }
        };
    }

    private static Message buildLimitNos(final String clOrdId, final int side,
                                          final double qty, final double price) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "D");
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setString(Symbol.FIELD, "AAPL");
        msg.setInt(Side.FIELD, side);
        msg.setInt(OrdType.FIELD, 2 /*Limit*/);
        msg.setInt(TimeInForce.FIELD, 0 /*DAY*/);
        msg.setDouble(OrderQty.FIELD, qty);
        msg.setDecimal(Price.FIELD, BigDecimal.valueOf(price));
        return msg;
    }

    private static Message buildMarketNos(final String clOrdId, final int side, final double qty) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "D");
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setString(Symbol.FIELD, "AAPL");
        msg.setInt(Side.FIELD, side);
        msg.setInt(OrdType.FIELD, 1 /*Market*/);
        msg.setInt(TimeInForce.FIELD, 0);
        msg.setDouble(OrderQty.FIELD, qty);
        return msg;
    }

    private static Message buildCancelReplace(final String clOrdId, final String origClOrdId,
                                               final double qty, final double price) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "G");
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setString(OrigClOrdID.FIELD, origClOrdId);
        msg.setString(Symbol.FIELD, "AAPL");
        msg.setInt(Side.FIELD, 1 /*Buy*/);
        msg.setInt(OrdType.FIELD, 2);
        msg.setInt(TimeInForce.FIELD, 0);
        msg.setDouble(OrderQty.FIELD, qty);
        msg.setDecimal(Price.FIELD, BigDecimal.valueOf(price));
        return msg;
    }

    private void seedOrder(final long orderId, final String clOrdId, final String symbol, final long qty,
                           final int execInst) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 1,
                0 /*Buy*/, 0 /*Limit*/, 0,
                100_000L, qty, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, execInst);
        MutableOrderContext ctx = new MutableOrderContext(immutable, symbol, "ACCT1");
        orderContextStore.put(ctx);
    }
}
