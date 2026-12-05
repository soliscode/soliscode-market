/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.UnavailableRefAction;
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
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0543 (ADR 056, section 2) — what [ArtioFixTranslator] puts in the log entries of the orders it
/// takes: a replace's command goes with a block of the order as the replace makes it, a new
/// order's, a suspended order's and a replace's block carry the value that the pre-trade checks
/// counted against the session's open exposure, and a client's cancel of a suspended order is an
/// end entry, not a command.
@Tag("unit")
class ArtioFixTranslatorClientBlockTest {

    private static final String NOW = "20260101-00:00:00.000";
    private static final String CLIENT = "CLIENT1";
    /// A notional is in currency × 10,000.
    private static final long DOLLAR = 10_000L;
    private static final int EQUITY = 1;
    /// Instrument 2 is a Treasury: its notional is percent of par.
    private static final int TREASURY = 2;
    private static final long NO_LIMIT = -1L;
    private static final long WIDE_LIMIT = 100_000_000 * DOLLAR;
    private static final int FIRM = 1;

    private final InMemoryInstrumentService instruments = new InMemoryInstrumentService();
    private final InMemoryMembershipService membership = new InMemoryMembershipService();
    private final SessionRegistry sessions = new SessionRegistry();
    private final OrderContextStore store = new OrderContextStore();
    private final BestPriceCache bestPrices = new BestPriceCache(16);
    /// The session exposure tracker of the translator made last.
    private OpenOrderTrackers exposure = new OpenOrderTrackers(-1);
    /// T-0584: the firm exposure tracker and the checks of the translator made last, and the firm
    /// that the orders are sent for (0: none).
    private FirmOpenOrderTracker firmExposure = new FirmOpenOrderTracker(Map.of());
    private @Nullable PreTradeValidator validator;
    private int firm;
    private final NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
    @SuppressWarnings("unchecked")
    private final SessionDispatcher dispatcher = new SessionDispatcher(new Transport[] {shard}, new int[] {0, 0, 0});
    private final List<String> rejections = new ArrayList<>();
    private final List<Long> suspendedCancels = new ArrayList<>();
    private final TypedCommands commands = new TypedCommands();
    private long nextOrderId = 1_000L;
    private int lastLength;

    @BeforeEach
    void setUp() {
        instruments.applyInstrumentCreated(new Instrument(EQUITY, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        instruments.applyInstrumentCreated(new Instrument(TREASURY, "UST10Y", 1, 0, 0, 1, 0, TradingMode.ORDER,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        membership.applyFirmCreated(new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membership.applyAccountCreated(new Account(7, 1, "ACCT7", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);
        sessions.register(new SessionRegistry.SessionInfo(
                "MARKET", CLIENT, 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        sessions.bindSessionId(1, Objects.requireNonNull(sessions.get("MARKET", CLIENT)));
    }

    // ------------------------------------------------------------ a replace

    @Test
    @DisplayName("a replace that passes its checks is dispatched with a block of the order as the replace makes it")
    void aReplacesBlockHoldsTheTermsAsApplied() {
        ArtioFixTranslator t = translator(WIDE_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        long orderId = dispatched(t, newOrder(t, "NOS-1", "55=AAPL|54=1|38=100|40=2|44=10|59=6|432=20990105|"
                + "1=ACCT7|"));
        t.blocks().clientSequence(77L);

        MatchingCommand replace = replace(t, "11=R-1|41=NOS-1|55=AAPL|54=1|40=2|38=120|44=11|111=40|110=20|59=6|"
                + "126=20990103-14:30:00|211=2|1096=12|");

        assertThat(rejections).isEmpty();
        assertThat(Objects.requireNonNull(replace).commandType()).isEqualTo(CommandType.CANCEL_REPLACE.wireValue());
        assertThat(t.blocks().dispatch(dispatcher, replace)).isTrue();
        assertThat(shard.plain).as("the replace did not go alone").isEmpty();
        assertThat(shard.sentCommands).last().isSameAs(replace);
        assertThat(shard.sentSequences).last().isEqualTo(77L);
        ClientBlock.Order block = lastBlock();
        assertThat(block.type()).isEqualTo(ClientBlock.TYPE_REPLACE);
        OrderContext order = block.order();
        assertThat(order.orderId()).as("the same order").isEqualTo(orderId);
        assertThat(order.clOrdId()).as("the replace's own ClOrdID").isEqualTo("R-1");
        assertThat(order.instrumentId()).isEqualTo(EQUITY);
        assertThat(order.sessionId()).isEqualTo(1);
        assertThat(order.orderType()).as("limit").isZero();
        assertThat(order.timeInForce()).as("good till date").isEqualTo(6);
        assertThat(order.price()).isEqualTo(PriceScale.parse("11"));
        assertThat(order.quantity()).isEqualTo(120L);
        assertThat(order.displayQuantity()).isEqualTo(40L);
        assertThat(order.minQuantity()).isEqualTo(20L);
        assertThat(order.gtdExpireAt()).as("the ExpireTime that the replace names")
                .isEqualTo(Instant.parse("2099-01-03T14:30:00Z").toEpochMilli());
        assertThat(order.expireDate()).as("the order's: the replace names none").isEqualTo("20990105");
        assertThat(order.accountId()).isEqualTo(7);
        assertThat(block.account()).as("the order's: the replace sends none").isEqualTo("ACCT7");
        assertThat(order.pegOffset()).isEqualTo(2);
        assertThat(order.pegLimitPrice()).isEqualTo(PriceScale.parse("12"));
        assertThat(order.execInst()).isZero();
        assertThat(block.execInstText()).as("the replace sends no ExecInst").isNull();
        assertThat(block.senderCompId()).isEqualTo(CLIENT);
        assertThat(block.counted()).as("120 × $11, the whole order as replaced").isEqualTo(1_320 * DOLLAR);
        assertThat(exposure.notionalOf(orderId)).as("what the session's tracker holds for it")
                .isEqualTo(block.counted());
        MutableOrderContext.PendingRequest pending =
                Objects.requireNonNull(Objects.requireNonNull(store.get(orderId)).pendingRequest());
        assertThat(order).as("the terms that the gateway applied").isEqualTo(pending.replacement());
    }

    @Test
    @DisplayName("a replace's block has the account and the ExecInst that the replace sends; 0 counted with no limit")
    void aReplacesBlockHasTheAccountAndExecInstAsSentOnTheReplace() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.ALLOW_CHANGE);
        long orderId = dispatched(t, newOrder(t, "NOS-2", "55=AAPL|54=1|38=100|40=2|44=10|"));

        MatchingCommand replace = replace(t, "11=R-2|41=NOS-2|55=AAPL|54=1|40=2|38=150|44=12|1=ACCT7|18=6|");

        assertThat(rejections).isEmpty();
        assertThat(t.blocks().dispatch(dispatcher, Objects.requireNonNull(replace))).isTrue();
        ClientBlock.Order block = lastBlock();
        assertThat(block.type()).isEqualTo(ClientBlock.TYPE_REPLACE);
        assertThat(block.order().orderId()).isEqualTo(orderId);
        assertThat(block.order().clOrdId()).isEqualTo("R-2");
        assertThat(block.order().timeInForce()).as("day, as the order").isZero();
        assertThat(block.order().gtdExpireAt()).isZero();
        assertThat(block.order().expireDate()).isNull();
        assertThat(block.order().quantity()).isEqualTo(150L);
        assertThat(block.order().price()).isEqualTo(PriceScale.parse("12"));
        assertThat(block.account()).as("as sent on the replace").isEqualTo("ACCT7");
        assertThat(block.order().accountId()).isEqualTo(7);
        assertThat(block.order().execInst()).isEqualTo(ExecInstFlags.PDI);
        assertThat(block.execInstText()).isEqualTo("6");
        assertThat(block.order().pegType()).isEqualTo(PegType.NONE.wireValue());
        assertThat(block.counted()).as("no open-exposure limit applies").isZero();
        assertThat(Objects.requireNonNull(store.get(orderId)).execInst()).as("applied to the order")
                .isEqualTo(ExecInstFlags.PDI);
    }

    @Test
    @DisplayName("a pegged order's replace has its peg type, offset and limit price in its block")
    void aPeggedOrdersReplaceHasItsPegValuesInItsBlock() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        long orderId = dispatched(t, newOrder(t, "PEG-1", "55=AAPL|54=2|38=100|40=P|44=10|1094=2|211=3|1096=11|"));
        ClientBlock.Order entered = lastBlock();
        assertThat(entered.type()).isEqualTo(ClientBlock.TYPE_ORDER);
        assertThat(entered.order().pegType()).isEqualTo(PegType.MID_PEG.wireValue());

        MatchingCommand replace = replace(t, "11=PEG-2|41=PEG-1|55=AAPL|54=2|40=P|38=100|44=10|1094=2|211=4|"
                + "1096=12|");

        assertThat(rejections).isEmpty();
        assertThat(t.blocks().dispatch(dispatcher, Objects.requireNonNull(replace))).isTrue();
        ClientBlock.Order block = lastBlock();
        assertThat(block.type()).isEqualTo(ClientBlock.TYPE_REPLACE);
        assertThat(block.order().orderId()).isEqualTo(orderId);
        assertThat(block.order().clOrdId()).isEqualTo("PEG-2");
        assertThat(block.order().pegType()).isEqualTo(PegType.MID_PEG.wireValue());
        assertThat(block.order().pegOffset()).isEqualTo(4);
        assertThat(block.order().pegLimitPrice()).isEqualTo(PriceScale.parse("12"));
        MutableOrderContext ctx = Objects.requireNonNull(store.get(orderId));
        assertThat(block.order().pegOffset()).as("as applied to the order").isEqualTo(ctx.pegOffset());
        assertThat(block.order().pegLimitPrice()).isEqualTo(ctx.pegLimitPrice());
    }

    @Test
    @DisplayName("a pegged order replaced with no peg field keeps its peg values in its block, not in its command")
    void aPeggedOrderReplacedWithNoPegFieldKeepsItsPegValuesInItsBlock() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        long orderId = dispatched(t, newOrder(t, "PEG-3", "55=AAPL|54=2|38=100|40=P|44=10|1094=2|211=3|1096=11|"));

        MatchingCommand replace = replace(t, "11=PEG-4|41=PEG-3|55=AAPL|54=2|40=P|38=150|44=10|");

        assertThat(rejections).isEmpty();
        assertThat(t.blocks().dispatch(dispatcher, Objects.requireNonNull(replace))).isTrue();
        ClientBlock.Order block = lastBlock();
        assertThat(block.type()).isEqualTo(ClientBlock.TYPE_REPLACE);
        assertThat(block.order().clOrdId()).isEqualTo("PEG-4");
        assertThat(block.order().quantity()).as("the replace's terms").isEqualTo(150L);
        assertThat(block.order().pegType()).as("the order's peg values").isEqualTo(PegType.MID_PEG.wireValue());
        assertThat(block.order().pegOffset()).isEqualTo(3);
        assertThat(block.order().pegLimitPrice()).isEqualTo(PriceScale.parse("11"));
        MutableOrderContext ctx = Objects.requireNonNull(store.get(orderId));
        assertThat(block.order().pegType()).as("as the gateway's context has them").isEqualTo(ctx.pegType());
        assertThat(block.order().pegOffset()).isEqualTo(ctx.pegOffset());
        assertThat(block.order().pegLimitPrice()).isEqualTo(ctx.pegLimitPrice());
        assertThat(commands.replacePeg).as("the command's peg values are what the replace names: none")
                .containsExactly((long) PegType.NONE.wireValue(), 0L, 0L);
    }

    @Test
    @DisplayName("where a replace's ExecInst is dropped, its block has the order's flags and no ExecInst text")
    void whereAReplacesExecInstIsDroppedItsBlockHasTheOrdersFlagsAndNoText() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.PRESERVE_ORIGINAL);
        long orderId = dispatched(t, newOrder(t, "NOS-6", "55=AAPL|54=1|38=100|40=2|44=10|18=6|"));
        assertThat(lastBlock().execInstText()).as("the new order's block has its text").isEqualTo("6");

        MatchingCommand replace = replace(t, "11=R-6|41=NOS-6|55=AAPL|54=1|40=2|38=150|44=10|18=F|");

        assertThat(rejections).isEmpty();
        assertThat(t.blocks().dispatch(dispatcher, Objects.requireNonNull(replace))).isTrue();
        ClientBlock.Order block = lastBlock();
        assertThat(block.type()).isEqualTo(ClientBlock.TYPE_REPLACE);
        assertThat(block.order().execInst()).as("the original flags").isEqualTo(ExecInstFlags.PDI);
        assertThat(block.execInstText()).as("the replace's text does not apply").isNull();
        assertThat(Objects.requireNonNull(store.get(orderId)).execInst()).isEqualTo(ExecInstFlags.PDI);
    }

    @Test
    @DisplayName("a replace that sends no ExecInst has the applied flags and no ExecInst text in its block")
    void aReplaceWithNoExecInstHasTheAppliedFlagsAndNoText() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.ALLOW_CHANGE);
        dispatched(t, newOrder(t, "NOS-7", "55=AAPL|54=1|38=100|40=2|44=10|18=6|"));

        MatchingCommand replace = replace(t, "11=R-7|41=NOS-7|55=AAPL|54=1|40=2|38=150|44=10|");

        assertThat(rejections).isEmpty();
        assertThat(t.blocks().dispatch(dispatcher, Objects.requireNonNull(replace))).isTrue();
        assertThat(lastBlock().order().execInst()).isEqualTo(ExecInstFlags.PDI);
        assertThat(lastBlock().execInstText()).isNull();
    }

    @Test
    @DisplayName("a replace that a check refuses leaves no block: the next command of the order goes alone")
    void aReplaceThatACheckRefusesLeavesNoBlock() {
        ArtioFixTranslator t = translator(1_500 * DOLLAR, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        long orderId = dispatched(t, newOrder(t, "NOS-3", "55=AAPL|54=1|38=100|40=2|44=10|"));

        assertThat(replace(t, "11=R-3|41=NOS-3|55=AAPL|54=1|40=2|38=200|44=10|")).as("$2,000 is over $1,500").isNull();

        assertThat(rejections).containsExactly("CANCEL:" + PreTradeValidator.OPEN_EXPOSURE_EXCEEDED);
        assertThat(t.blocks().dispatch(dispatcher, new SessionDispatcherTest.StubMatchingCommand(
                CommandType.CANCEL_REPLACE.wireValue(), EQUITY, 1, orderId))).isTrue();
        assertThat(shard.sent).as("only the new order's").hasSize(1);
        assertThat(shard.plain).hasSize(1);
        assertThat(exposure.notionalOf(orderId)).as("still the order as it was").isEqualTo(1_000 * DOLLAR);
    }

    @Test
    @DisplayName("a replace whose block does not fit an entry is refused: nothing is counted, sent or changed")
    void aReplaceTooLongForAnEntryIsRefusedUncounted() {
        ArtioFixTranslator t = translator(WIDE_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        long orderId = dispatched(t, newOrder(t, "NOS-4", "55=AAPL|54=1|38=100|40=2|44=10|"));
        MutableOrderContext ctx = Objects.requireNonNull(store.get(orderId));
        OrderContext before = ctx.terms();
        // No decoder of this release passes a text this long (T-0508); a view that does, as one will.
        String clOrdId = "R".repeat(ClientBlock.MAX_LENGTH);
        OeCancelReplaceView view = (OeCancelReplaceView) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {OeCancelReplaceView.class}, (proxy, method, args) -> {
                    Object value = replaceField(method.getName(), clOrdId, "NOS-4");
                    return value != null ? value : zeroOf(method.getReturnType());
                });

        assertThat(t.cancelReplace(view, 1, 0, CLIENT, 0, null, callback())).isNull();

        assertThat(rejections).containsExactly("CANCEL:" + NewOrderBlocks.TOO_LONG_TEXT);
        assertThat(exposure.notionalOf(orderId)).as("the larger replace was not counted").isEqualTo(1_000 * DOLLAR);
        assertThat(ctx.terms()).as("the order's terms").isEqualTo(before);
        assertThat(ctx.clOrdId()).isEqualTo("NOS-4");
        assertThat(ctx.isPendingReplace()).isFalse();
        assertThat(ctx.pendingRequest()).isNull();
        assertThat(store.lookupByClOrdId(clOrdId)).as("the replace's ClOrdID names nothing").isNull();
        assertThat(store.lookupByClOrdId("NOS-4")).isEqualTo(orderId);
        assertThat(shard.sent).as("only the new order's").hasSize(1);
        assertThat(shard.plain).isEmpty();

        MatchingCommand next = replace(t, "11=R-4|41=NOS-4|55=AAPL|54=1|40=2|38=300|44=10|");
        assertThat(next).as("the order can still be replaced").isNotNull();
        assertThat(t.blocks().dispatch(dispatcher, Objects.requireNonNull(next))).isTrue();
        assertThat(lastBlock().counted()).isEqualTo(3_000 * DOLLAR);
    }

    // ---------------------------------------------------------- a new order

    @Test
    @DisplayName("a limit order's block has the counted value: price times quantity on the instrument's basis")
    void aLimitOrdersBlockHasTheCountedValue() {
        ArtioFixTranslator t = translator(WIDE_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);

        long equity = dispatched(t, newOrder(t, "LMT-1", "55=AAPL|54=1|38=100|40=2|44=10|"));
        assertThat(lastBlock().type()).isEqualTo(ClientBlock.TYPE_ORDER);
        assertThat(lastBlock().order().orderId()).isEqualTo(equity);
        assertThat(lastBlock().counted()).as("100 × $10, per unit").isEqualTo(1_000 * DOLLAR);

        long treasury = dispatched(t, newOrder(t, "LMT-2", "55=UST10Y|54=1|38=1000000|40=2|44=99.5|"));
        assertThat(lastBlock().order().orderId()).isEqualTo(treasury);
        assertThat(lastBlock().counted()).as("one million face at 99.5 percent of par")
                .isEqualTo(995_000 * DOLLAR);
        assertThat(exposure.notionalOf(treasury)).isEqualTo(995_000 * DOLLAR);
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("a market order's block has the value counted at the reference price that the check used")
    void aMarketOrdersBlockHasTheValueFromItsReferencePrice() {
        ArtioFixTranslator t = translator(WIDE_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        bestPrices.update(EQUITY, PriceScale.parse("99"), PriceScale.parse("101"));

        long buy = dispatched(t, newOrder(t, "MKT-1", "55=AAPL|54=1|38=100|40=1|"));
        assertThat(rejections).isEmpty();
        assertThat(lastBlock().order().price()).as("the order has no price").isZero();
        assertThat(lastBlock().counted()).as("a buy, at the best ask of 101").isEqualTo(10_100 * DOLLAR);
        assertThat(exposure.notionalOf(buy)).isEqualTo(10_100 * DOLLAR);

        bestPrices.update(EQUITY, PriceScale.parse("98"), PriceScale.parse("103"));
        dispatched(t, newOrder(t, "MKT-2", "55=AAPL|54=2|38=100|40=1|"));
        assertThat(lastBlock().counted()).as("a sell, at the best bid of 98").isEqualTo(9_800 * DOLLAR);
    }

    @Test
    @DisplayName("with no open-exposure limit a new order's block has 0 counted, also after an order that was counted")
    void withNoLimitANewOrdersBlockHasZeroCounted() {
        ArtioFixTranslator limited = translator(WIDE_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        dispatched(limited, newOrder(limited, "LMT-3", "55=AAPL|54=1|38=100|40=2|44=10|"));
        assertThat(lastBlock().counted()).isEqualTo(1_000 * DOLLAR);

        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        dispatched(t, newOrder(t, "LMT-4", "55=AAPL|54=1|38=100|40=2|44=10|"));
        assertThat(lastBlock().order().clOrdId()).isEqualTo("LMT-4");
        assertThat(lastBlock().counted()).isZero();
    }

    // ------------------------------------------------- T-0584: the firm counts

    @Test
    @DisplayName("T-0584: under a firm-wide limit, a new order's and a replace's blocks carry firmCounted, "
            + "restingCounted and the instrument's notional basis")
    void aNewOrdersAndAReplacesBlocksCarryTheFirmCounts() {
        firm = FIRM;
        ArtioFixTranslator t = translator(NO_LIMIT, WIDE_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        RestingOrderCounts counts = new RestingOrderCounts(0, 10, 0);
        Objects.requireNonNull(validator).setRestingOrderCounts(counts);

        long orderId = dispatched(t, newOrder(t, "NOS-F1", "55=AAPL|54=1|38=100|40=2|44=10|1=ACCT7|"));
        ClientBlock.Order block = lastBlock();
        assertThat(block.counted()).as("no session limit").isZero();
        assertThat(block.firmCounted()).as("100 × $10").isEqualTo(1_000 * DOLLAR);
        assertThat(block.restingCounted()).isTrue();
        assertThat(block.basis()).isEqualTo(NotionalBasis.DEFAULT);
        assertThat(firmExposure.notionalOf(orderId)).isEqualTo(block.firmCounted());

        MatchingCommand replace = replace(t, "11=R-F1|41=NOS-F1|55=AAPL|54=1|40=2|38=120|44=11|");
        assertThat(rejections).isEmpty();
        assertThat(t.blocks().dispatch(dispatcher, Objects.requireNonNull(replace))).isTrue();
        ClientBlock.Order replaced = lastBlock();
        assertThat(replaced.type()).isEqualTo(ClientBlock.TYPE_REPLACE);
        assertThat(replaced.firmCounted()).as("120 × $11, as after the replace").isEqualTo(1_320 * DOLLAR);
        assertThat(replaced.restingCounted()).as("still counted for the firm").isTrue();
        assertThat(counts.countOfFirm(FIRM)).as("a replace is the same order").isEqualTo(1);

        long treasury = dispatched(t, newOrder(t, "NOS-F2", "55=UST10Y|54=1|38=100|40=2|44=99|"));
        ClientBlock.Order par = lastBlock();
        assertThat(par.basis()).isEqualTo(new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1L));
        assertThat(par.firmCounted()).isEqualTo(firmExposure.notionalOf(treasury)).isPositive();
    }

    @Test
    @DisplayName("T-0584: a suspended order's entry carries the firm counts too")
    void aSuspendedOrdersEntryCarriesTheFirmCounts() {
        firm = FIRM;
        ArtioFixTranslator t = translator(NO_LIMIT, WIDE_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        Objects.requireNonNull(validator).setRestingOrderCounts(new RestingOrderCounts(0, 10, 0));

        assertThat(newOrder(t, "SUS-F", "55=AAPL|54=1|38=100|40=2|44=10|18=S|")).isNull();

        assertThat(rejections).isEmpty();
        ClientBlock.Order block = ClientBlock.decode(shard.suspended.get(0), 0, shard.suspended.get(0).length);
        assertThat(block.firmCounted()).isEqualTo(1_000 * DOLLAR);
        assertThat(block.restingCounted()).isTrue();
    }

    @Test
    @DisplayName("T-0584: with no firm-wide limit and no firm, the block counts nothing for a firm")
    void withoutAFirmLimitTheBlockCountsNothingForAFirm() {
        ArtioFixTranslator t = translator(WIDE_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        Objects.requireNonNull(validator).setRestingOrderCounts(new RestingOrderCounts(0, 10, 0));

        dispatched(t, newOrder(t, "NOS-N", "55=AAPL|54=1|38=100|40=2|44=10|"));

        ClientBlock.Order block = lastBlock();
        assertThat(block.counted()).isEqualTo(1_000 * DOLLAR);
        assertThat(block.firmCounted()).isZero();
        assertThat(block.restingCounted()).as("firm 0 is not counted for a firm").isFalse();
    }

    @Test
    @DisplayName("T-0584: with a stale copy, a replace that raises neither quantity nor price goes through, and one "
            + "that raises the quantity is rejected: the translator names the order being replaced")
    void aStaleCopyRejectsOnlyAReplaceThatAdds() {
        firm = FIRM;
        ArtioFixTranslator t = translator(NO_LIMIT, WIDE_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        PreTradeValidatorPublishedTotalsTest.FakeTotals totals = new PreTradeValidatorPublishedTotalsTest.FakeTotals();
        Objects.requireNonNull(validator).setPublishedTotals(new PublishedTotalsGuard(totals, 1_000_000_000L,
                PublishedTotalsGuard.WhenStale.REJECT, id -> id == FIRM, () -> 0L));
        dispatched(t, newOrder(t, "NOS-S1", "55=AAPL|54=1|38=100|40=2|44=10|"));
        dispatched(t, newOrder(t, "NOS-S2", "55=AAPL|54=1|38=100|40=2|44=10|"));
        totals.age = Long.MAX_VALUE;

        MatchingCommand smaller = replace(t, "11=R-S1|41=NOS-S1|55=AAPL|54=1|40=2|38=80|44=10|");
        assertThat(rejections).as("80 at 10 adds nothing to 100 at 10").isEmpty();
        assertThat(t.blocks().dispatch(dispatcher, Objects.requireNonNull(smaller))).isTrue();

        assertThat(replace(t, "11=R-S2|41=NOS-S2|55=AAPL|54=1|40=2|38=150|44=10|")).isNull();
        assertThat(rejections).singleElement().asString().contains(PublishedTotalsGuard.STALE_TEXT);
    }

    // ------------------------------------------------------ a suspended order

    @Test
    @DisplayName("a suspended order's entry has the counted value and the client's sequence number")
    void aSuspendedOrdersEntryHasTheCountedValue() {
        ArtioFixTranslator t = translator(WIDE_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        t.blocks().clientSequence(31L);

        assertThat(newOrder(t, "SUS-1", "55=AAPL|54=1|38=100|40=2|44=10|18=S|")).isNull();

        assertThat(rejections).isEmpty();
        assertThat(shard.suspended).hasSize(1);
        assertThat(shard.suspendedSequences).containsExactly(31L);
        ClientBlock.Order block = ClientBlock.decode(shard.suspended.get(0), 0, shard.suspended.get(0).length);
        assertThat(block.type()).isEqualTo(ClientBlock.TYPE_SUSPENDED);
        assertThat(block.counted()).as("100 × $10").isEqualTo(1_000 * DOLLAR);
        assertThat(exposure.notionalOf(block.order().orderId())).isEqualTo(1_000 * DOLLAR);
    }

    @Test
    @DisplayName("a client's cancel of a suspended order sends one end entry, as cancelled, and no command to matching")
    void aSuspendedOrdersCancelSendsOneEndEntryAndNoCommand() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        List<Long> ended = new ArrayList<>();
        t.blocks().suspendedExpiry(ctx -> { }, ended::add);
        assertThat(newOrder(t, "SUS-2", "55=AAPL|54=1|38=100|40=2|44=10|18=S|")).isNull();
        long orderId = Objects.requireNonNull(store.lookupByClOrdId("SUS-2"));

        t.blocks().clientSequence(41L);
        assertThat(cancel(t, "11=CXL-1|41=SUS-2|55=AAPL|54=1|")).as("no command: the engine never had it").isNull();

        assertThat(rejections).isEmpty();
        assertThat(suspendedCancels).containsExactly(orderId);
        assertThat(shard.ends).containsExactly(
                new NewOrderBlocksTest.End(EQUITY, orderId, Transport.END_CANCELLED, "CXL-1", 41L));
        assertThat(Objects.requireNonNull(store.get(orderId)).isCancelRequested()).isTrue();
        assertThat(ended).as("its expiry is not followed any more").containsExactly(orderId);

        t.blocks().clientSequence(42L);
        assertThat(cancel(t, "11=CXL-2|41=CXL-1|55=AAPL|54=1|")).isNull();
        assertThat(cancel(t, "11=CXL-3|41=SUS-2|55=AAPL|54=1|")).isNull();

        assertThat(shard.ends).as("a second cancel sends nothing more").hasSize(1);
        assertThat(ended).hasSize(1);
        assertThat(shard.plain).as("no command went to matching").isEmpty();
        assertThat(shard.sent).isEmpty();
        assertThat(shard.suspended).as("the order's own entry").hasSize(1);
    }

    @Test
    @DisplayName("T-0543: a suspended good-till-date order taken by the translator is ended by the expiry monitor at "
            + "its expiry; one that its client cancelled first sends nothing then")
    void aSuspendedGoodTillDateOrderIsEndedByTheMonitorAtItsExpiry() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        long[] now = {Instant.parse("2098-12-31T00:00:00Z").toEpochMilli()};
        List<Long> cancels = new ArrayList<>();
        GtdExpiryMonitor monitor = new GtdExpiryMonitor(dispatcher, (sessionId, instrumentId, orderId) -> {
            cancels.add(orderId);
            return new SessionDispatcherTest.StubMatchingCommand(CommandType.CANCEL.wireValue(), instrumentId,
                    sessionId, orderId);
        }, () -> now[0]);
        t.blocks().suspendedExpiry(monitor::track, monitor::suspendedEnded); // as market-app wires them
        assertThat(newOrder(t, "GTD-1", "55=AAPL|54=1|38=100|40=2|44=10|59=6|126=20990103-14:30:00|18=S|"))
                .isNull();
        assertThat(newOrder(t, "GTD-2", "55=AAPL|54=1|38=100|40=2|44=10|59=6|126=20990103-14:30:00|18=S|"))
                .isNull();
        assertThat(rejections).isEmpty();
        long expiring = Objects.requireNonNull(store.lookupByClOrdId("GTD-1"));
        long cancelled = Objects.requireNonNull(store.lookupByClOrdId("GTD-2"));
        assertThat(monitor.pendingCount()).as("both are followed to their expiry").isEqualTo(2);
        assertThat(monitor.expireOverdue()).as("neither is due yet").isZero();

        t.blocks().clientSequence(15L);
        assertThat(cancel(t, "11=CXL-G2|41=GTD-2|55=AAPL|54=1|")).isNull();
        assertThat(monitor.pendingCount()).as("the cancelled one is followed no more").isEqualTo(1);
        now[0] = Instant.parse("2099-01-04T00:00:00Z").toEpochMilli();
        assertThat(monitor.expireOverdue()).isEqualTo(1);

        assertThat(shard.ends).containsExactly(
                new NewOrderBlocksTest.End(EQUITY, cancelled, Transport.END_CANCELLED, "CXL-G2", 15L),
                new NewOrderBlocksTest.End(EQUITY, expiring, Transport.END_EXPIRED, "", 0L));
        assertThat(cancels).as("no cancel command: the engine never had either").isEmpty();
        assertThat(shard.plain).isEmpty();
        assertThat(monitor.isExpiring(expiring)).isFalse();
        assertThat(monitor.expireOverdue()).as("nothing more at a later sweep").isZero();
        assertThat(shard.ends).hasSize(2);
    }

    @Test
    @DisplayName("T-0543: a suspended order's cancel whose end the shard does not take is sent by the next cancel")
    void aSuspendedOrdersCancelWhoseEndIsNotTakenIsSentByTheNextCancel() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        assertThat(newOrder(t, "SUS-3", "55=AAPL|54=1|38=100|40=2|44=10|18=S|")).isNull();
        long orderId = Objects.requireNonNull(store.lookupByClOrdId("SUS-3"));
        shard.closed = true;
        t.blocks().clientSequence(51L);

        assertThat(cancel(t, "11=CXL-A|41=SUS-3|55=AAPL|54=1|")).isNull();
        assertThat(shard.ends).isEmpty();
        MutableOrderContext ctx = Objects.requireNonNull(store.get(orderId));
        assertThat(ctx.isCancelRequested()).as("the end is still due").isFalse();
        assertThat(ctx.clOrdId()).as("nothing of the order changed").isEqualTo("SUS-3");
        assertThat(store.lookupByClOrdId("SUS-3")).isEqualTo(orderId);
        assertThat(store.lookupByClOrdId("CXL-A")).isNull();
        assertThat(suspendedCancels).as("the sink is not told").isEmpty();
        assertThat(rejections).isEmpty();

        shard.closed = false;
        t.blocks().clientSequence(52L);
        assertThat(cancel(t, "11=CXL-B|41=SUS-3|55=AAPL|54=1|")).as("naming the same order").isNull();

        assertThat(rejections).isEmpty();
        assertThat(shard.ends).containsExactly(
                new NewOrderBlocksTest.End(EQUITY, orderId, Transport.END_CANCELLED, "CXL-B", 52L));
        assertThat(ctx.isCancelRequested()).isTrue();
        assertThat(ctx.clOrdId()).isEqualTo("CXL-B");
        assertThat(store.lookupByClOrdId("CXL-B")).isEqualTo(orderId);
        assertThat(suspendedCancels).containsExactly(orderId);
    }

    @Test
    @DisplayName("T-0543: a suspended order's cancel whose end the transport refuses with an exception is answered as "
            + "an internal error, and the order is unchanged")
    void aSuspendedOrdersCancelWhoseEndThrowsLeavesTheOrderUnchanged() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        List<Long> ended = new ArrayList<>();
        t.blocks().suspendedExpiry(ctx -> { }, ended::add);
        assertThat(newOrder(t, "SUS-4", "55=AAPL|54=1|38=100|40=2|44=10|18=S|")).isNull();
        long orderId = Objects.requireNonNull(store.lookupByClOrdId("SUS-4"));
        shard.refusedText = "a ClOrdID longer than 64 characters";

        assertThat(cancel(t, "11=CXL-LONG|41=SUS-4|55=AAPL|54=1|")).isNull();

        assertThat(rejections).as("as any failure of the translation").containsExactly("CANCEL:Internal error");
        MutableOrderContext ctx = Objects.requireNonNull(store.get(orderId));
        assertThat(ctx.isCancelRequested()).isFalse();
        assertThat(ctx.clOrdId()).isEqualTo("SUS-4");
        assertThat(store.lookupByClOrdId("SUS-4")).isEqualTo(orderId);
        assertThat(store.lookupByClOrdId("CXL-LONG")).isNull();
        assertThat(suspendedCancels).isEmpty();
        assertThat(ended).isEmpty();
        assertThat(shard.ends).isEmpty();

        shard.refusedText = null;
        t.blocks().clientSequence(53L);
        assertThat(cancel(t, "11=CXL-OK|41=SUS-4|55=AAPL|54=1|")).isNull();
        assertThat(shard.ends).containsExactly(
                new NewOrderBlocksTest.End(EQUITY, orderId, Transport.END_CANCELLED, "CXL-OK", 53L));
        assertThat(suspendedCancels).containsExactly(orderId);
    }

    @Test
    @DisplayName("T-0543: a client's cancel has its own ClOrdID on its command, and the order reports as before")
    void aClientsCancelHasItsOwnClOrdIdOnItsCommand() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        long orderId = dispatched(t, newOrder(t, "NOS-8", "55=AAPL|54=1|38=100|40=2|44=10|"));

        MatchingCommand cancel = Objects.requireNonNull(cancel(t, "11=CXL-8|41=NOS-8|55=AAPL|54=1|"));

        assertThat(cancel.clOrdId()).as("the cancel's own").isEqualTo("CXL-8");
        assertThat(cancel.orderId()).isEqualTo(orderId);
        assertThat(t.blocks().dispatch(dispatcher, cancel)).isTrue();
        assertThat(shard.plain).hasSize(1);
        assertThat(shard.plain.get(0).clOrdId()).as("as the shard is given it").isEqualTo("CXL-8");
        MutableOrderContext ctx = Objects.requireNonNull(store.get(orderId));
        assertThat(ctx.clOrdId()).isEqualTo("CXL-8");
        assertThat(ctx.prevClOrdId()).as("the OrigClOrdID of the cancel's confirmation").isEqualTo("NOS-8");
        assertThat(ctx.lastAcceptedClOrdId()).as("what a refused cancel puts back").isEqualTo("NOS-8");
        assertThat(Objects.requireNonNull(ctx.pendingRequest()).priorClOrdId()).isEqualTo("NOS-8");
        assertThat(ctx.isCancelRequested()).isTrue();
    }

    @Test
    @DisplayName("T-0543: a cancel that the gateway makes itself has no ClOrdID")
    void aGatewayMadeCancelHasNoClOrdId() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        long orderId = dispatched(t, newOrder(t, "NOS-9", "55=AAPL|54=1|38=100|40=2|44=10|"));

        MatchingCommand own = t.buildCancel(1, EQUITY, orderId);

        assertThat(own).as("a command that could take one").isInstanceOf(NewOrderBlocksTest.NamedCommand.class);
        assertThat(own.clOrdId()).isEmpty();
        assertThat(own.commandType()).isEqualTo(CommandType.CANCEL.wireValue());
        assertThat(Objects.requireNonNull(store.get(orderId)).clOrdId()).as("the order is not renamed")
                .isEqualTo("NOS-9");
    }

    @Test
    @DisplayName("a cancel of an order that is not suspended is a command, with no end entry")
    void aCancelOfAnOrderThatIsNotSuspendedIsACommand() {
        ArtioFixTranslator t = translator(NO_LIMIT, ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
        long orderId = dispatched(t, newOrder(t, "NOS-5", "55=AAPL|54=1|38=100|40=2|44=10|"));
        t.blocks().clientSequence(43L);

        MatchingCommand cancel = Objects.requireNonNull(cancel(t, "11=CXL-5|41=NOS-5|55=AAPL|54=1|"));

        assertThat(cancel.commandType()).isEqualTo(CommandType.CANCEL.wireValue());
        assertThat(cancel.orderId()).isEqualTo(orderId);
        assertThat(t.blocks().dispatch(dispatcher, cancel)).isTrue();
        assertThat(shard.ends).isEmpty();
        assertThat(shard.plain).containsExactly(cancel);
        assertThat(shard.plainSequences).containsExactly(43L);
        assertThat(shard.sent).as("only the new order's block").hasSize(1);
    }

    // ------------------------------------------------------------- helpers

    /// A translator over a validator with the session open-exposure limit given, whose blocks go
    /// to the test's shard.
    private ArtioFixTranslator translator(final long maxOpenExposure, final ExecInstCancelReplacePolicy policy) {
        return translator(maxOpenExposure, NO_LIMIT, policy);
    }

    /// T-0584: with a firm-wide open-exposure limit as well, for the firm counts in the block.
    private ArtioFixTranslator translator(final long maxOpenExposure, final long maxFirmExposure,
            final ExecInstCancelReplacePolicy policy) {
        MarketStateManager market = new MarketStateManager();
        market.open();
        SessionTradingStateCache states = new SessionTradingStateCache();
        states.setState(EQUITY, TradingState.CONTINUOUS);
        states.setState(TREASURY, TradingState.CONTINUOUS);
        InMemorySystemConfigService config = new InMemorySystemConfigService();
        RiskConfig risk = new RiskConfig(-1, -1, -1, -1, -1, maxOpenExposure, maxFirmExposure, -1);
        for (final LimitType type : LimitType.values()) {
            config.applyReplayed(Objects.requireNonNull(RiskKeys.BY_LIMIT_TYPE.get(type)), risk.limitFor(type));
        }
        exposure = new OpenOrderTrackers(maxOpenExposure);
        firmExposure = new FirmOpenOrderTracker(maxFirmExposure > 0 ? Map.of(FIRM, maxFirmExposure) : Map.of());
        validator = new PreTradeValidator(
                instruments, new LastTradePriceCache(16), bestPrices, market, states, sessions,
                new KillSwitchRegistry(), membership,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                new PositionStore(), new DailyVolumeStore(), exposure, firmExposure,
                new LimitResolver(config), Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        validator.setPegConfig(new PegConfig(true,
                Set.of(PegType.MID_PEG.wireValue(), PegType.BID_PEG.wireValue(), PegType.ASK_PEG.wireValue()),
                OffsetMode.ANY_OFFSET, UnavailableRefAction.ACCEPT_AND_HOLD, NonContPhaseAction.HOLD_DORMANT, 8));
        validator.setNotionalBasisLookup(new EffectiveConfigLookup() {
            @Override
            public <T> @Nullable T effectiveValue(final int instrumentId, final GroupableField<T> field) {
                return null;
            }

            @Override
            public NotionalBasis notionalBasis(final int instrumentId) {
                return instrumentId == TREASURY
                        ? new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1L) : NotionalBasis.DEFAULT;
            }
        });
        ArtioFixTranslator t = new ArtioFixTranslator(instruments, membership, sessions, store, validator,
                commands, allFeatures(), policy);
        t.blocks().via(dispatcher, () -> new MatchingDispatchFailureHandler(store));
        return t;
    }

    private static MarketFeatureSet allFeatures() {
        return new MarketFeatureSet(EnumSet.allOf(OrderTypeFeature.class), EnumSet.allOf(TifFeature.class),
                EnumSet.allOf(SideFeature.class), EnumSet.allOf(PegTypeFeature.class),
                EnumSet.allOf(ExecInstFeature.class), EnumSet.allOf(MassOpFeature.class),
                EnumSet.allOf(QuoteFeature.class), EnumSet.allOf(CrossMultilegFeature.class),
                EnumSet.allOf(PostTradeFeature.class), EnumSet.allOf(MarketDataFeature.class),
                EnumSet.allOf(PreTradeFeature.class), EnumSet.allOf(SessionLayerFeature.class),
                EnumSet.allOf(AuxChannelFeature.class));
    }

    /// Dispatches a new order's command as the acceptor does, and gives the order's id.
    private long dispatched(final ArtioFixTranslator t, final @Nullable MatchingCommand command) {
        assertThat(rejections).isEmpty();
        MatchingCommand taken = Objects.requireNonNull(command);
        int blocksBefore = shard.sent.size();
        assertThat(t.blocks().dispatch(dispatcher, taken)).isTrue();
        assertThat(shard.sent).as("the new order went with its block").hasSize(blocksBefore + 1);
        return taken.orderId();
    }

    private ClientBlock.Order lastBlock() {
        byte[] bytes = shard.sent.get(shard.sent.size() - 1);
        return ClientBlock.decode(bytes, 0, bytes.length);
    }

    private @Nullable MatchingCommand newOrder(final ArtioFixTranslator t, final String clOrdId,
            final String fields) {
        UnsafeBuffer b = message("35=D|11=" + clOrdId + "|21=1|" + fields + "60=" + NOW + "|");
        return t.translateNewOrder(b, 0, lastLength, 1, nextOrderId++, firm, CLIENT, 0, null, callback());
    }

    private @Nullable MatchingCommand replace(final ArtioFixTranslator t, final String fields) {
        UnsafeBuffer b = message("35=G|" + fields + "60=" + NOW + "|");
        return t.translateCancelReplace(b, 0, lastLength, 1, firm, CLIENT, 0, null, callback());
    }

    private @Nullable MatchingCommand cancel(final ArtioFixTranslator t, final String fields) {
        UnsafeBuffer b = message("35=F|" + fields + "60=" + NOW + "|");
        return t.translateCancel(b, 0, lastLength, 1, CLIENT, null, callback());
    }

    private UnsafeBuffer message(final String pipeDelimitedBody) {
        String body = pipeDelimitedBody.replace('|', '\u0001');
        byte[] bytes = ("8=FIX.4.4\u00019=" + body.length() + "\u0001" + body + "10=000\u0001")
                .getBytes(StandardCharsets.US_ASCII);
        lastLength = bytes.length;
        return new UnsafeBuffer(bytes);
    }

    private ArtioFixTranslator.RejectionCallback callback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final long orderId, final String reason) {
                rejections.add("ORDER:" + reason);
            }

            @Override
            public void rejectCancel(final String reason) {
                rejections.add("CANCEL:" + reason);
            }

            @Override
            public void onSuspendedCancel(final MutableOrderContext ctx) {
                suspendedCancels.add(ctx.orderId());
            }
        };
    }

    /// A field of a replace to a day limit order to buy 300 AAPL at 10, or `null` for one it lacks.
    private static @Nullable Object replaceField(final String name, final String clOrdId,
            final String origClOrdId) {
        return switch (name) {
            case "clOrdId" -> clOrdId;
            case "origClOrdId" -> origClOrdId;
            case "symbol" -> "AAPL";
            case "hasSymbol", "hasOrderType", "hasPrice", "hasHandlInst" -> true;
            case "side" -> OeSide.BUY;
            case "rawSide" -> (int) '1';
            case "orderType" -> OeOrdType.LIMIT;
            case "rawOrderType" -> (int) '2';
            case "handlInst" -> 1;
            case "timeInForce" -> OeTimeInForce.DAY;
            case "price" -> 10L * DOLLAR;
            case "orderQty" -> 300L;
            default -> null;
        };
    }

    private static @Nullable Object zeroOf(final Class<?> type) {
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return type == CharSequence.class ? "" : null; // a view with no problem has none
    }

    /// Makes commands of the type that each request is, as the venue's factory does.
    private static final class TypedCommands implements ArtioFixTranslator.MatchingCommandFactory {
        /// The peg type, offset and limit price of the last replace's command.
        private final List<Long> replacePeg = new ArrayList<>();

        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            return new SessionDispatcherTest.StubMatchingCommand(CommandType.NEW_ORDER.wireValue(), instrumentId,
                    sessionId, orderId);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return new NewOrderBlocksTest.NamedCommand(CommandType.CANCEL.wireValue(), instrumentId, sessionId,
                    orderId);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            replacePeg.clear();
            replacePeg.addAll(List.of((long) pegType, (long) pegOffset, pegLimitPrice));
            return new SessionDispatcherTest.StubMatchingCommand(CommandType.CANCEL_REPLACE.wireValue(),
                    instrumentId, sessionId, orderId);
        }
    }
}
