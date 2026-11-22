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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of `FIXTranslatorAuctionTifTest` exercising [ArtioFixTranslator] —
/// Artio-native message construction (T-0131 closure, zero-QFJ).
@Tag("unit")
class ArtioFixTranslatorAuctionTifTest {

    private static final byte[] STUB_TRANSACT_TIME =
            "20260101-00:00:00.000".getBytes(StandardCharsets.US_ASCII);

    /// FIX 4.4 OrdRejReason: UNSUPPORTED_ORDER_CHARACTERISTIC (11).
    private static final int UNSUPPORTED_ORDER_CHARACTERISTIC = 11;

    private ArtioFixTranslator translator;
    private SessionTradingStateCache tradingStateCache;
    private List<RejectRecord> rejections;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(1, "firm1", false, false, 0L, 0L),
                Principal.SYSTEM);

        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1,
                Objects.requireNonNull(sessionRegistry.get("MARKET", "CLIENT1")));

        OrderContextStore orderContextStore = new OrderContextStore();

        MarketStateManager msm = new MarketStateManager();
        msm.open();
        tradingStateCache = new SessionTradingStateCache();
        tradingStateCache.setState(1, TradingState.PRE_OPEN);

        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        translator = new ArtioFixTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, new EchoCommandFactory());

        rejections = new ArrayList<>();
    }

    private MatchingCommand call(final NewOrderSingleEncoder nos, final long orderId) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(nos);
        return translator.translateNewOrder(
                f.buffer(), f.offset(), f.length(),
                1, orderId, 0, "CLIENT1", 0, null, rejectCallback());
    }

    @Test
    @DisplayName("should decode moo when legacy ord type m and tif opg")
    void shouldDecodeMooWhenLegacyOrdTypeMAndTifOpg() {
        NewOrderSingleEncoder nos = buildAuctionNos("M-001", "AAPL", '1', 'M', '2', 100L, 0L);

        MatchingCommand cmd = Objects.requireNonNull(call(nos, 1L));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.MOO.wireValue());
    }

    @Test
    @DisplayName("should decode moo when modern ord type 1 and tif opg")
    void shouldDecodeMooWhenModernOrdType1AndTifOpg() {
        NewOrderSingleEncoder nos = buildAuctionNos("M-002", "AAPL", '1', '1', '2', 100L, 0L);

        MatchingCommand cmd = Objects.requireNonNull(call(nos, 2L));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.MOO.wireValue());
    }

    @Test
    @DisplayName("should decode loo when modern ord type 2 and tif opg")
    void shouldDecodeLooWhenModernOrdType2AndTifOpg() {
        NewOrderSingleEncoder nos = buildAuctionNos("M-003", "AAPL", '1', '2', '2', 100L, 50L);

        MatchingCommand cmd = Objects.requireNonNull(call(nos, 3L));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.LOO.wireValue());
    }

    @Test
    @DisplayName("should decode moc when legacy ord type c and tif clo")
    void shouldDecodeMocWhenLegacyOrdTypeCAndTifClo() {
        tradingStateCache.setState(1, TradingState.PRE_CLOSE);
        NewOrderSingleEncoder nos = buildAuctionNos("M-004", "AAPL", '1', 'C', '5', 100L, 0L);

        MatchingCommand cmd = Objects.requireNonNull(call(nos, 4L));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.MOC.wireValue());
    }

    @Test
    @DisplayName("should decode moc when modern ord type 1 and tif clo")
    void shouldDecodeMocWhenModernOrdType1AndTifClo() {
        tradingStateCache.setState(1, TradingState.PRE_CLOSE);
        NewOrderSingleEncoder nos = buildAuctionNos("M-005", "AAPL", '1', '1', '5', 100L, 0L);

        MatchingCommand cmd = Objects.requireNonNull(call(nos, 5L));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.MOC.wireValue());
    }

    @Test
    @DisplayName("should decode loc when modern ord type 2 and tif clo")
    void shouldDecodeLocWhenModernOrdType2AndTifClo() {
        tradingStateCache.setState(1, TradingState.PRE_CLOSE);
        NewOrderSingleEncoder nos = buildAuctionNos("M-006", "AAPL", '1', '2', '5', 100L, 50L);

        MatchingCommand cmd = Objects.requireNonNull(call(nos, 6L));

        assertThat(rejections).isEmpty();
        assertThat(cmd.orderType()).isEqualTo(OrderType.LOC.wireValue());
    }

    @Test
    @DisplayName("should reject at translator when legacy ord type m without tif")
    void shouldRejectAtTranslatorWhenLegacyOrdTypeMWithoutTif() {
        NewOrderSingleEncoder nos = buildAuctionNos("M-007", "AAPL", '1', 'M', '\0', 100L, 0L);

        MatchingCommand cmd = call(nos, 7L);

        assertThat(cmd).isNull();
        assertThat(rejections).hasSize(1);
        assertThat(rejections.get(0).reason).isEqualTo(UNSUPPORTED_ORDER_CHARACTERISTIC);
        assertThat(rejections.get(0).text).isEqualTo("Incoherent OrdType/TIF combination");
    }

    @Test
    @DisplayName("should pass gtc through when modern tif 1")
    void shouldPassGtcThroughWhenModernTif1() {
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        NewOrderSingleEncoder nos = buildAuctionNos("M-008", "AAPL", '1', '2', '1', 100L, 50L);

        MatchingCommand cmd = Objects.requireNonNull(call(nos, 8L));

        assertThat(rejections).isEmpty();
        assertThat(cmd.timeInForce()).isEqualTo(1);
    }

    private ArtioFixTranslator.RejectionCallback rejectCallback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final long orderId, final String reason) {
                rejections.add(new RejectRecord(0, reason));
            }
            @Override
            public void rejectOrderWithReason(final long orderId,
                                               final int ordRejReason, final String reason) {
                rejections.add(new RejectRecord(ordRejReason, reason));
            }
            @Override
            public void rejectCancel(final String reason) {
                rejections.add(new RejectRecord(0, reason));
            }
        };
    }

    private static NewOrderSingleEncoder buildAuctionNos(final String clOrdId, final String symbol,
                                                          final char side, final char ordType,
                                                          final char tif, final long qty,
                                                          final long price) {
        NewOrderSingleEncoder enc = new NewOrderSingleEncoder();
        enc.clOrdID(clOrdId);
        enc.handlInst('1');
        enc.instrument().symbol(symbol);
        enc.side(side);
        enc.ordType(ordType);
        if (tif != '\0') {
            enc.timeInForce(tif);
        }
        enc.orderQtyData().orderQty(qty, 0);
        if (price > 0) {
            enc.price(price, 0);
        }
        enc.transactTime(STUB_TRANSACT_TIME);
        return enc;
    }

    private record RejectRecord(int reason, String text) {}

    private static final class EchoCommandFactory
            implements ArtioFixTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            return cmd(1, sessionId, instrumentId, orderId, side, orderType,
                    timeInForce, price, qty);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            return cmd(2, sessionId, instrumentId, orderId, 0, 0, 0, 0L, 0L);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            return cmd(3, sessionId, instrumentId, orderId, side, orderType,
                    timeInForce, price, qty);
        }

        private MatchingCommand cmd(final int type, final int sid, final int instrId, final long ordId,
                                     final int side, final int ot, final int tif, final long price, final long qty) {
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
                @Override public int timeInForce()          { return tif; }
                @Override public long receiptTimestampNs()  { return 0; }
                @Override public String clOrdId()           { return ""; }
            };
        }
    }
}
