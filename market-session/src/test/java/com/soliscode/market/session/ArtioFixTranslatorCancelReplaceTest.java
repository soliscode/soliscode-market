/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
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
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.OrderCancelReplaceRequestEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of [FIXTranslatorCancelReplaceTest] exercising [ArtioFixTranslator].
@Tag("unit")
class ArtioFixTranslatorCancelReplaceTest {

    private InMemoryInstrumentService instrumentService;
    private InMemoryMembershipService membershipService;
    private SessionRegistry sessionRegistry;
    private OrderContextStore orderContextStore;
    private PreTradeValidator preTradeValidator;
    private StubMatchingCommandFactory commandFactory;
    private ArtioFixTranslator translator;
    private List<String> rejections;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L),
                Principal.SYSTEM);
        membershipService.applyAccountCreated(
                new Account(1, 1, "ACCT1", false,
                        0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);

        sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        orderContextStore = new OrderContextStore();

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);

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

    private void seedOrder(final long orderId, final String clOrdId, final String symbol, final long qty) {
        OrderContext immutable = new OrderContext(
                orderId, clOrdId, 1, 1,
                0, 0, 0, 10_000L, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, symbol, "ACCT1");
        orderContextStore.put(ctx);
    }

    private OrderCancelReplaceRequestEncoder cancelReplaceMsg(final String origClOrdId, final String newClOrdId,
                                                                final String symbol,
                                                                final long qty, final String price) {
        // Parse the dotted-decimal price into (long, scale) for the strict encoder.
        int dot = price.indexOf('.');
        final long priceValue;
        final int priceScale;
        if (dot >= 0) {
            priceValue = Long.parseLong(price.substring(0, dot) + price.substring(dot + 1));
            priceScale = price.length() - dot - 1;
        } else {
            priceValue = Long.parseLong(price);
            priceScale = 0;
        }
        OrderCancelReplaceRequestEncoder enc = new OrderCancelReplaceRequestEncoder();
        enc.origClOrdID(origClOrdId);
        enc.clOrdID(newClOrdId);
        enc.handlInst('1');
        enc.instrument().symbol(symbol);
        enc.side('1');
        enc.orderQtyData().orderQty(qty, 0);
        enc.price(priceValue, priceScale);
        enc.ordType('2');
        enc.transactTime("20260101-00:00:00.000".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return enc;
    }

    private MatchingCommand call(final OrderCancelReplaceRequestEncoder ocrr) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(ocrr);
        return translator.translateCancelReplace(
                f.buffer(), f.offset(), f.length(),
                1, 0, "SENDER", 0, null, rejectCallback());
    }

    @Test
    @DisplayName("should translate valid cancel replace")
    void shouldTranslateValidCancelReplace() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        OrderCancelReplaceRequestEncoder ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200L, "1.5");

        MatchingCommand cmd = Objects.requireNonNull(call(ocrr));

        assertThat(cmd).isNotNull();
        assertThat(cmd.commandType()).isEqualTo(3);
        assertThat(cmd.orderId()).isEqualTo(1L);
        assertThat(cmd.quantity()).isEqualTo(200L);
        assertThat(rejections).isEmpty();
    }

    @Test
    @DisplayName("should set pending replace flag on original order")
    void shouldSetPendingReplaceFlagOnOriginalOrder() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        OrderCancelReplaceRequestEncoder ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200L, "1.5");

        call(ocrr);

        MutableOrderContext origCtx = Objects.requireNonNull(orderContextStore.get(1L));
        assertThat(origCtx.isPendingReplace()).isTrue();
    }

    @Test
    @DisplayName("should update cl ord id index")
    void shouldUpdateClOrdIdIndex() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        OrderCancelReplaceRequestEncoder ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200L, "1.5");

        call(ocrr);

        assertThat(orderContextStore.lookupByClOrdId("ORD-002")).isEqualTo(1L);
    }

    @Test
    @DisplayName("should reject when symbol mismatch")
    void shouldRejectWhenSymbolMismatch() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        OrderCancelReplaceRequestEncoder ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "GOOG", 200L, "1.5");

        MatchingCommand cmd = call(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Symbol mismatch");
    }

    @Test
    @DisplayName("should reject when order already terminal")
    void shouldRejectWhenOrderAlreadyTerminal() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(1L));
        ctx.addFill(100L, 10_000L);

        OrderCancelReplaceRequestEncoder ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200L, "1.5");

        MatchingCommand cmd = call(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("terminal");
    }

    @Test
    @DisplayName("should reject when order pending replace")
    void shouldRejectWhenOrderPendingReplace() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        Objects.requireNonNull(orderContextStore.get(1L)).setPendingReplace(true);

        OrderCancelReplaceRequestEncoder ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200L, "1.5");

        MatchingCommand cmd = call(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("pending replace");
    }

    @Test
    @DisplayName("should reject when orig cl ord id unknown")
    void shouldRejectWhenOrigClOrdIdUnknown() throws Exception {
        OrderCancelReplaceRequestEncoder ocrr = cancelReplaceMsg("UNKNOWN", "ORD-002", "AAPL", 200L, "1.5");

        MatchingCommand cmd = call(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Unknown OrigClOrdID");
    }

    @Test
    @DisplayName("should reject when side changed")
    void shouldRejectWhenSideChanged() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        OrderCancelReplaceRequestEncoder ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200L, "1.5");
        ocrr.side('2');

        MatchingCommand cmd = call(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Side cannot be changed");
    }

    @Test
    @DisplayName("should reject when new cl ord id is duplicate")
    void shouldRejectWhenNewClOrdIdIsDuplicate() throws Exception {
        seedOrder(1L, "ORD-001", "AAPL", 100L);
        seedOrder(2L, "ORD-002", "AAPL", 100L);

        OrderCancelReplaceRequestEncoder ocrr = cancelReplaceMsg("ORD-001", "ORD-002", "AAPL", 200L, "1.5");

        MatchingCommand cmd = call(ocrr);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0)).contains("Duplicate ClOrdID");
    }

    private static final class StubMatchingCommandFactory
            implements ArtioFixTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                                         final int side, final int orderType, final int accountId, final int firmId,
                                         final long price, final long stopPrice, final long qty, final long displayQty,
                                         final long minQty, final int timeInForce,
                                         final long receiptTimestampNs, final String clOrdId,
                                         final byte pegType, final int pegOffset, final long pegLimitPrice,
                                         final int execInstFlags) {
            return stubCommand(1, sessionId, instrumentId, orderId, side, orderType, price, qty);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return stubCommand(2, sessionId, instrumentId, orderId, 0, 0, 0, 0);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                                               final int side, final int orderType, final int accountId,
                                               final int firmId,
                                               final long price, final long stopPrice, final long qty,
                                               final long displayQty,
                                               final long minQty, final int timeInForce,
                                               final long receiptTimestampNs, final String clOrdId,
                                               final byte pegType, final int pegOffset, final long pegLimitPrice,
                                               final int execInstFlags) {
            return stubCommand(3, sessionId, instrumentId, orderId, side, orderType, price, qty);
        }

        private MatchingCommand stubCommand(final int cmdType, final int sessionId, final int instrumentId,
                                             final long orderId, final int side, final int orderType,
                                             final long price, final long qty) {
            return new MatchingCommand() {
                @Override public int commandType() { return cmdType; }
                @Override public int sessionId() { return sessionId; }
                @Override public int instrumentId() { return instrumentId; }
                @Override public long orderId() { return orderId; }
                @Override public int side() { return side; }
                @Override public int orderType() { return orderType; }
                @Override public int accountId() { return 0; }
                @Override public int firmId() { return 0; }
                @Override public long price() { return price; }
                @Override public long stopPrice() { return 0; }
                @Override public long quantity() { return qty; }
                @Override public long displayQuantity() { return 0; }
                @Override public long minQuantity() { return 0; }
                @Override public long receiptTimestampNs() { return 0; }
                @Override public String clOrdId() { return ""; }
            };
        }
    }
}
