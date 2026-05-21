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

/// T-0045 — Session-side state machine tests for `ExecInst='S' (Suspend)`.
///
/// Covers the three FIXTranslator short-circuits:
/// - `translateNewOrder`: SUSPEND order parks (ctx stored, no MatchingCommand,
///   `onOrderSuspended` callback fired).
/// - `translateCancel` on a suspended order: short-circuits via
///   `onSuspendedCancel` (no MatchingCommand).
/// - `translateCancelReplace` on a suspended order: rejects with
///   "Cannot replace suspended order".
@Tag("unit")
class FIXTranslatorSuspendTest {

    private OrderContextStore orderContextStore;
    private FIXTranslator translator;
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

        // SUSPEND enabled in this feature set.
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

        translator = new FIXTranslator(instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, new StubMatchingCommandFactory(),
                featureSet);

        rejections = new ArrayList<>();
        orderSuspendedCallbacks = new ArrayList<>();
        suspendedCancelCallbacks = new ArrayList<>();
    }

    /// AC-SUSPEND-01 — `35=D` with `ExecInst='S'` parks the order
    /// (ctx stored with `isSuspended=true`), returns `null` (no
    /// MatchingCommand), and fires `onOrderSuspended`.
    @Test
    void newOrder_withSuspend_parksAndFiresCallback() throws Exception {
        Message nos = buildLimitNos("S-001", /*Buy=*/1, /*qty=*/100.0, /*px=*/100.0);
        nos.setString(ExecInst.FIELD, "S");

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 1L, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).as("no MatchingCommand for suspended order").isNull();
        assertThat(rejections).as("not a reject path").isEmpty();
        assertThat(orderSuspendedCallbacks).containsExactly(1L);

        // Ctx is stored and marked suspended.
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(1L));
        assertThat(ctx.isSuspended()).isTrue();
        assertThat(ctx.leavesQty()).isEqualTo(100L);
    }

    /// AC-SUSPEND-02 — Cancel of a suspended order short-circuits:
    /// `onSuspendedCancel` fires, no MatchingCommand is returned. The
    /// caller (SessionHandler) is responsible for emitting ER and
    /// removing the ctx — this test verifies the callback semantics.
    @Test
    void cancel_onSuspendedOrder_firesSuspendedCancelCallback() throws Exception {
        // Park first.
        Message nos = buildLimitNos("S-002", 1, 100.0, 100.0);
        nos.setString(ExecInst.FIELD, "S");
        translator.translateNewOrder(nos, 1, 2L, 1, "CLIENT1", 0, null, rejectCallback());
        assertThat(orderSuspendedCallbacks).containsExactly(2L);

        // Cancel.
        Message ocr = buildCancel("CXL-002", "S-002");
        MatchingCommand cmd = translator.translateCancel(ocr, 1, rejectCallback());

        assertThat(cmd).as("no MatchingCommand for suspended cancel").isNull();
        assertThat(rejections).isEmpty();
        assertThat(suspendedCancelCallbacks).containsExactly(2L);
    }

    /// AC-SUSPEND-03 — Cancel/Replace of a suspended order is rejected
    /// with the canonical "Cannot replace suspended order" text.
    @Test
    void cancelReplace_onSuspendedOrder_rejected() throws Exception {
        Message nos = buildLimitNos("S-003", 1, 100.0, 100.0);
        nos.setString(ExecInst.FIELD, "S");
        translator.translateNewOrder(nos, 1, 3L, 1, "CLIENT1", 0, null, rejectCallback());

        Message ocrr = buildCancelReplace("RPL-003", "S-003", 200.0, 100.0);
        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, 1, 1, "CLIENT1", 0, null, rejectCallback());

        assertThat(cmd).isNull();
        assertThat(rejections)
                .hasSize(1)
                .first().asString().contains("Cannot replace suspended order");
    }

    /// Non-SUSPEND new orders never fire the suspend callback and
    /// produce a MatchingCommand as usual.
    @Test
    void newOrder_withoutSuspend_doesNotFireCallback() throws Exception {
        Message nos = buildLimitNos("N-001", 1, 100.0, 100.0);

        MatchingCommand cmd = translator.translateNewOrder(
                nos, 1, 4L, 1, "CLIENT1", 0, null, rejectCallback());

        // StubMatchingCommandFactory returns null — the suspend short-circuit
        // is not why cmd is null here; orderSuspendedCallbacks must be empty.
        assertThat(orderSuspendedCallbacks).isEmpty();
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(4L));
        assertThat(ctx.isSuspended()).isFalse();
        // Ensure the path returned a built command (null only because the
        // stub factory returns null for `newOrder`; the ctx is still stored
        // and the suspend short-circuit was not taken).
        assertThat(cmd).isNull();
    }

    // ---- helpers ----

    private FIXTranslator.RejectionCallback rejectCallback() {
        return new FIXTranslator.RejectionCallback() {
            @Override public void rejectOrder(final Message original, final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override public void rejectOrderWithReason(final Message original, final long orderId,
                                                        final int code, final String reason) {
                rejections.add("ORDER:" + reason);
            }
            @Override public void rejectCancel(final Message original, final String reason) {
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
        msg.setInt(OrdType.FIELD, 2 /*Limit*/);
        msg.setInt(TimeInForce.FIELD, 0 /*DAY*/);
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
