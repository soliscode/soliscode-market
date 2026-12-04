/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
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
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;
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

    @Test
    @DisplayName("T-0520: a suspended order's log entry is sent: its block alone, which says that it is suspended")
    void aSuspendedOrdersEntryIsSent() {
        NewOrderBlocksTest.BlockTransport shard = shards();
        NewOrderSingleEncoder nos = buildLimitNos("S-520", '1', 100L, "100");
        nos.execInst("S");
        nos.account("ACCT1");

        assertThat(callNewOrder(nos, 20L)).as("no command: the engine never sees it").isNull();

        assertThat(orderSuspendedCallbacks).containsExactly(20L);
        assertThat(shard.sent).isEmpty();
        assertThat(shard.plain).isEmpty();
        assertThat(shard.suspended).hasSize(1);
        ClientBlock.Order block = ClientBlock.decode(shard.suspended.get(0), 0, shard.suspended.get(0).length);
        assertThat(block.type()).isEqualTo(ClientBlock.TYPE_SUSPENDED);
        assertThat(block.order().orderId()).isEqualTo(20L);
        assertThat(block.order().clOrdId()).isEqualTo("S-520");
        assertThat(block.order().quantity()).isEqualTo(100L);
        assertThat(block.order().execInst() & ExecInstFlags.SUSPEND).isEqualTo(ExecInstFlags.SUSPEND);
        assertThat(block.execInstText()).isEqualTo("S");
        assertThat(block.account()).isEqualTo("ACCT1");
        assertThat(block.senderCompId()).isEqualTo("CLIENT1");
    }

    @Test
    @DisplayName("T-0520: a suspended order whose entry cannot be sent is refused, and its context removed")
    void aSuspendedOrderWhoseEntryCannotBeSentIsRefused() {
        NewOrderBlocksTest.BlockTransport shard = shards();
        shard.closed = true;
        NewOrderSingleEncoder nos = buildLimitNos("S-521", '1', 100L, "100");
        nos.execInst("S");

        assertThat(callNewOrder(nos, 21L)).isNull();

        assertThat(orderSuspendedCallbacks).as("not told that it is suspended").isEmpty();
        assertThat(rejections).hasSize(1).first().asString().contains("Venue busy");
        assertThat(orderContextStore.get(21L)).isNull();
        assertThat(orderContextStore.lookupByClOrdId("S-521")).isNull();
    }

    @Test
    @DisplayName("T-0520: a new order's block holds its ExecInst and its account as sent (T-0347's fault)")
    void aNewOrdersBlockHoldsExecInstAndAccount() {
        NewOrderBlocksTest.BlockTransport shard = shards();
        NewOrderSingleEncoder nos = buildLimitNos("B-520", '1', 100L, "100");
        nos.execInst("6");
        nos.account("ACCT1");
        callNewOrder(nos, 22L); // the stub's factory makes no command; the dispatch below is the acceptor's

        assertThat(rejections).isEmpty();
        assertThat(translator.blocks().dispatch(dispatcher(shard),
                new SessionDispatcherTest.StubMatchingCommand(CommandType.NEW_ORDER.wireValue(), 1, 1, 22L))).isTrue();

        assertThat(shard.sent).hasSize(1);
        ClientBlock.Order block = ClientBlock.decode(shard.sent.get(0), 0, shard.sent.get(0).length);
        assertThat(block.type()).isEqualTo(ClientBlock.TYPE_ORDER);
        assertThat(block.order()).isEqualTo(Objects.requireNonNull(orderContextStore.get(22L)).terms());
        assertThat(block.order().execInst()).isEqualTo(ExecInstFlags.PDI);
        assertThat(block.execInstText()).isEqualTo("6");
        assertThat(block.account()).isEqualTo("ACCT1");
        assertThat(block.senderCompId()).isEqualTo("CLIENT1");
    }

    @Test
    @DisplayName("T-0520: an order whose text has a byte over ASCII is accepted as before")
    void aTextWithAByteOverAsciiIsAccepted() {
        NewOrderBlocksTest.BlockTransport shard = shards();
        NewOrderSingleEncoder nos = buildLimitNos("B-521", '1', 100L, "100");
        nos.account(new byte[] {'C', 'A', 'F', (byte) 0xE9});
        callNewOrder(nos, 25L);

        assertThat(rejections).as("not refused: master took such an order").isEmpty();
        assertThat(orderContextStore.get(25L)).isNotNull();
        assertThat(translator.blocks().dispatch(dispatcher(shard),
                new SessionDispatcherTest.StubMatchingCommand(CommandType.NEW_ORDER.wireValue(), 1, 1, 25L))).isTrue();
        ClientBlock.Order block = ClientBlock.decode(shard.sent.get(0), 0, shard.sent.get(0).length);
        assertThat(block.account()).as("the decoder reads the field as ASCII: the byte is lost before the block")
                .isEqualTo("CAF?");
    }

    @Test
    @DisplayName("T-0520: an order whose block does not fit an entry is refused before anything is stored or sent")
    void anOrderTooLongForAnEntryIsRefused() {
        NewOrderBlocksTest.BlockTransport shard = shards();
        // No decoder of this release passes a text this long (T-0508); a view that does, as one will.
        String clOrdId = "C".repeat(ClientBlock.MAX_LENGTH);
        OeNewOrderView view = (OeNewOrderView) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {OeNewOrderView.class}, (proxy, method, args) -> {
                    Object value = limitOrderField(method.getName(), clOrdId);
                    return value != null ? value : zeroOf(method.getReturnType());
                });

        assertThat(translator.newOrder(view, 1, 23L, 1, "CLIENT1", 0, null, rejectCallback())).isNull();

        assertThat(rejections).containsExactly("ORDER:" + NewOrderBlocks.TOO_LONG_TEXT);
        assertThat(orderContextStore.get(23L)).as("nothing is stored").isNull();
        assertThat(shard.sent).isEmpty();
        assertThat(shard.suspended).isEmpty();
        assertThat(shard.plain).isEmpty();

        NewOrderSingleEncoder next = buildLimitNos("N-524", '1', 100L, "100");
        callNewOrder(next, 24L);
        assertThat(orderContextStore.get(24L)).as("the next order is taken").isNotNull();
    }

    @Test
    @DisplayName("T-0543: a client's cancel of a suspended order sends one end entry, as cancelled, and no command")
    void aSuspendedOrdersCancelSendsOneEndEntry() {
        NewOrderBlocksTest.BlockTransport shard = shards();
        NewOrderSingleEncoder nos = buildLimitNos("S-543", '1', 100L, "100");
        nos.execInst("S");
        translator.blocks().clientSequence(8L);
        assertThat(callNewOrder(nos, 30L)).isNull();
        assertThat(shard.suspendedSequences).as("the order's own entry").containsExactly(8L);

        translator.blocks().clientSequence(9L);
        assertThat(callCancel(buildCancel("CXL-543", "S-543"))).as("no command: the engine never had it").isNull();

        assertThat(rejections).isEmpty();
        assertThat(suspendedCancelCallbacks).containsExactly(30L);
        assertThat(shard.ends).as("with the cancel's own ClOrdID")
                .containsExactly(new NewOrderBlocksTest.End(1, 30L, Transport.END_CANCELLED, "CXL-543", 9L));
        assertThat(Objects.requireNonNull(orderContextStore.get(30L)).isCancelRequested()).isTrue();

        translator.blocks().clientSequence(10L);
        assertThat(callCancel(buildCancel("CXL-544", "CXL-543"))).isNull();

        assertThat(shard.ends).as("a second cancel sends nothing more").hasSize(1);
        assertThat(shard.plain).as("no command went to matching").isEmpty();
        assertThat(shard.sent).isEmpty();
    }

    @Test
    @DisplayName("T-0543: with no open-exposure limit a suspended order's entry and a new order's block count 0")
    void withNoExposureLimitTheBlocksCountZero() {
        NewOrderBlocksTest.BlockTransport shard = shards();
        NewOrderSingleEncoder suspended = buildLimitNos("S-545", '1', 100L, "100");
        suspended.execInst("S");
        callNewOrder(suspended, 31L);
        callNewOrder(buildLimitNos("N-545", '1', 100L, "100"), 32L);
        assertThat(translator.blocks().dispatch(dispatcher(shard),
                new SessionDispatcherTest.StubMatchingCommand(CommandType.NEW_ORDER.wireValue(), 1, 1, 32L))).isTrue();

        assertThat(rejections).isEmpty();
        assertThat(ClientBlock.decode(shard.suspended.get(0), 0, shard.suspended.get(0).length).counted()).isZero();
        assertThat(ClientBlock.decode(shard.sent.get(0), 0, shard.sent.get(0).length).counted()).isZero();
    }

    /// A field of a day limit order to buy 100 AAPL at 100, or `null` for a field that it lacks.
    private static @Nullable Object limitOrderField(final String name, final String clOrdId) {
        return switch (name) {
            case "clOrdId" -> clOrdId;
            case "symbol" -> "AAPL";
            case "hasSymbol", "hasOrderType", "hasPrice", "hasHandlInst", "hasTimeInForce" -> true;
            case "side" -> OeSide.BUY;
            case "rawSide" -> (int) '1';
            case "orderType" -> OeOrdType.LIMIT;
            case "rawOrderType" -> (int) '2';
            case "handlInst" -> 1;
            case "timeInForce" -> OeTimeInForce.DAY;
            case "rawTimeInForce" -> (int) '0';
            case "price" -> 100L * 10_000L;
            case "orderQty" -> 100L;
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

    /// Gives the translator a shard that keeps the blocks, as a matching cluster's transport does.
    private NewOrderBlocksTest.BlockTransport shards() {
        NewOrderBlocksTest.BlockTransport shard = new NewOrderBlocksTest.BlockTransport();
        translator.blocks().via(dispatcher(shard), () -> new MatchingDispatchFailureHandler(orderContextStore));
        return shard;
    }

    @SuppressWarnings("unchecked")
    private static SessionDispatcher dispatcher(final NewOrderBlocksTest.BlockTransport shard) {
        return new SessionDispatcher(new Transport[] {shard}, new int[] {0, 0});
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
