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

/// Mirror of [FIXTranslatorSuspendTest] exercising [ArtioFixTranslator].
@Tag("unit")
class ArtioFixTranslatorSuspendTest {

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
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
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

    private MatchingCommand callNewOrder(final Message nos, final long orderId) {
        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(nos);
        return translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, orderId, 1, "CLIENT1", 0, null, rejectCallback());
    }

    private MatchingCommand callCancel(final Message ocr) {
        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(ocr);
        return translator.translateCancel(f.buffer(), f.offset(), f.length(), 1, rejectCallback());
    }

    private MatchingCommand callCancelReplace(final Message ocrr) {
        ArtioFixTranslatorTestSupport.Frame f = ArtioFixTranslatorTestSupport.toBuffer(ocrr);
        return translator.translateCancelReplace(
                f.buffer(), f.offset(), f.length(),
                1, 1, "CLIENT1", 0, null, rejectCallback());
    }

    @Test
    void newOrder_withSuspend_parksAndFiresCallback() throws Exception {
        Message nos = buildLimitNos("S-001", 1, 100.0, 100.0);
        nos.setString(ExecInst.FIELD, "S");

        MatchingCommand cmd = callNewOrder(nos, 1L);

        assertThat(cmd).isNull();
        assertThat(rejections).isEmpty();
        assertThat(orderSuspendedCallbacks).containsExactly(1L);

        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(1L));
        assertThat(ctx.isSuspended()).isTrue();
        assertThat(ctx.leavesQty()).isEqualTo(100L);
    }

    @Test
    void cancel_onSuspendedOrder_firesSuspendedCancelCallback() throws Exception {
        Message nos = buildLimitNos("S-002", 1, 100.0, 100.0);
        nos.setString(ExecInst.FIELD, "S");
        callNewOrder(nos, 2L);
        assertThat(orderSuspendedCallbacks).containsExactly(2L);

        Message ocr = buildCancel("CXL-002", "S-002");
        MatchingCommand cmd = callCancel(ocr);

        assertThat(cmd).isNull();
        assertThat(rejections).isEmpty();
        assertThat(suspendedCancelCallbacks).containsExactly(2L);
    }

    @Test
    void cancelReplace_onSuspendedOrder_rejected() throws Exception {
        Message nos = buildLimitNos("S-003", 1, 100.0, 100.0);
        nos.setString(ExecInst.FIELD, "S");
        callNewOrder(nos, 3L);

        Message ocrr = buildCancelReplace("RPL-003", "S-003", 200.0, 100.0);
        MatchingCommand cmd = callCancelReplace(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections)
                .hasSize(1)
                .first().asString().contains("Cannot replace suspended order");
    }

    @Test
    void newOrder_withoutSuspend_doesNotFireCallback() throws Exception {
        Message nos = buildLimitNos("N-001", 1, 100.0, 100.0);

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

    private static Message buildLimitNos(final String clOrdId, final int side,
                                          final double qty, final double price) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "D");
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setString(Symbol.FIELD, "AAPL");
        msg.setInt(Side.FIELD, side);
        msg.setInt(OrdType.FIELD, 2);
        msg.setInt(TimeInForce.FIELD, 0);
        msg.setDouble(OrderQty.FIELD, qty);
        msg.setDecimal(Price.FIELD, BigDecimal.valueOf(price));
        return msg;
    }

    private static Message buildCancel(final String clOrdId, final String origClOrdId) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "F");
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setString(OrigClOrdID.FIELD, origClOrdId);
        msg.setString(Symbol.FIELD, "AAPL");
        msg.setInt(Side.FIELD, 1);
        return msg;
    }

    private static Message buildCancelReplace(final String clOrdId, final String origClOrdId,
                                               final double qty, final double price) throws Exception {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "G");
        msg.setString(ClOrdID.FIELD, clOrdId);
        msg.setString(OrigClOrdID.FIELD, origClOrdId);
        msg.setString(Symbol.FIELD, "AAPL");
        msg.setInt(Side.FIELD, 1);
        msg.setInt(OrdType.FIELD, 2);
        msg.setInt(TimeInForce.FIELD, 0);
        msg.setDouble(OrderQty.FIELD, qty);
        msg.setDecimal(Price.FIELD, BigDecimal.valueOf(price));
        return msg;
    }
}
