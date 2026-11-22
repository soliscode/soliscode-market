/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.UnavailableRefAction;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0425: the branches of [PreTradeValidator]'s checks the step-by-step tests leave out: the
/// instrument's own halt and suspension, the LAST_PEG reference, the phase gate, PDI on a sell,
/// MinQty and MaxFloor against each order type, the peg's limit price, the firm exposure and
/// position limits, the RFQ request checks and the market order's reference price.
@Tag("unit")
class PreTradeValidatorBranchesTest {

    private static final int INSTRUMENT = 1;
    private static final int FIRM = 10;
    private static final long TICK = 100L;

    private final LastTradePriceCache lastTrade = new LastTradePriceCache(16);
    private final BestPriceCache bestPrices = new BestPriceCache(16);
    private final MarketStateManager market = new MarketStateManager();
    private final SessionTradingStateCache states = new SessionTradingStateCache();
    private final InMemoryMembershipService membership = new InMemoryMembershipService();
    private final InMemoryInstrumentService instruments = new InMemoryInstrumentService();
    private final InMemorySystemConfigService config = new InMemorySystemConfigService();
    private final OpenOrderTrackers sessionTracker = new OpenOrderTrackers(-1);
    @SuppressWarnings("NullAway")
    private PreTradeValidator validator;

    @BeforeEach
    void setUp() {
        market.open();
        states.setState(INSTRUMENT, TradingState.CONTINUOUS);
        instrument(false, false, 0L, 0L);
        SessionRegistry sessions = new SessionRegistry();
        sessions.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        sessions.bindSessionId(1, Objects.requireNonNull(sessions.get("SENDER", "TARGET")));
        limits(RiskConfig.NONE);
        validator = new PreTradeValidator(
                instruments, lastTrade, bestPrices, market, states, sessions, new KillSwitchRegistry(),
                membership,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                new PositionStore(), new DailyVolumeStore(), sessionTracker,
                new FirmOpenOrderTracker(Map.of(FIRM, -1L)), new LimitResolver(config),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
    }

    // ------------------------------------------------------------ instrument

    @Test
    @DisplayName("an order for an instrument the venue does not know is refused as unknown")
    void anOrderForAnUnknownInstrumentIsRefused() {
        assertThat(validator.validate(limit(Side.BUY, 10 * TICK, 10), 99, null, "D", 0, "SENDER", 0, now()))
                .isEqualTo("Unknown instrument");
    }

    @Test
    @DisplayName("an instrument halted or suspended in reference data refuses orders while matching trades it")
    void anInstrumentHaltedOrSuspendedInReferenceDataRefusesOrders() {
        instrument(true, false, 0L, 0L);
        assertThat(validate(limit(Side.BUY, 10 * TICK, 10))).isEqualTo("Instrument halted");
        instrument(false, true, 0L, 0L);
        assertThat(validate(limit(Side.BUY, 10 * TICK, 10))).isEqualTo("Instrument suspended");
        instrument(false, false, 0L, 0L);
        assertThat(validate(limit(Side.BUY, 10 * TICK, 10))).isNull();
    }

    // ------------------------------------------------------------------ pegs

    @Test
    @DisplayName("a LAST_PEG order needs a last trade when an unavailable reference is refused")
    void aLastPegOrderNeedsALastTrade() {
        validator.setPegConfig(pegs(UnavailableRefAction.REJECT));
        OrderContext lastPeg = peg(PegType.LAST_PEG, 0L);
        assertThat(validate(lastPeg)).isEqualTo("Reference price unavailable for peg order");
        lastTrade.updateClob(INSTRUMENT, 10 * TICK);
        assertThat(validate(lastPeg)).isNull();
    }

    @Test
    @DisplayName("a peg order's limit price is held to the tick and the maximum price")
    void aPegOrdersLimitPriceIsHeldToTheTickAndTheMaximum() {
        instrument(false, false, 0L, 20 * TICK);
        validator.setPegConfig(pegs(UnavailableRefAction.ACCEPT_AND_HOLD));
        assertThat(validate(peg(PegType.MID_PEG, 10 * TICK + 1)))
                .isEqualTo("Peg limit price not a multiple of tick size");
        assertThat(validate(peg(PegType.MID_PEG, 21 * TICK)))
                .isEqualTo(PreTradeValidator.PEG_LIMIT_PRICE_ABOVE_MAXIMUM);
        assertThat(validate(peg(PegType.MID_PEG, 20 * TICK))).isNull();
    }

    // ---------------------------------------------------------------- phases

    @Test
    @DisplayName("a collecting phase refuses a market order and takes a limit or auction-only order")
    void aCollectingPhaseRefusesAMarketOrder() {
        states.setState(INSTRUMENT, TradingState.PRE_CLOSE);
        assertThat(validate(order(Side.BUY, OrderType.MARKET, 3, 0L, 10, 0L, 0L, 0)))
                .isEqualTo("Order type not permitted in current market phase: PRE_CLOSE");
        assertThat(validate(limit(Side.BUY, 10 * TICK, 10))).isNull();
        assertThat(validate(order(Side.BUY, OrderType.LOC, TimeInForce.CLO.wireValue(), 10 * TICK, 10, 0L, 0L, 0)))
                .as("an auction-only order passes the phase gate").isNull();
    }

    // ------------------------------------------------------------------- PDI

    @Test
    @DisplayName("PDI refuses the order types that cannot rest")
    void pdiRefusesTheOrderTypesThatCannotRest() {
        for (final OrderType type : new OrderType[] {OrderType.IOC, OrderType.FOK, OrderType.STOP}) {
            assertThat(validate(order(Side.BUY, type, 0, 10 * TICK, 10, 0L, 0L, ExecInstFlags.PDI)))
                    .as(type.name()).isEqualTo("PDI ExecInst incompatible with order type");
        }
    }

    @Test
    @DisplayName("a PDI sell may not reach the best bid and a PDI buy with no ask rests")
    void aPdiSellMayNotReachTheBestBid() {
        OrderContext sellAtTen = order(Side.SELL, OrderType.LIMIT, 0, 10 * TICK, 10, 0L, 0L, ExecInstFlags.PDI);
        assertThat(validate(sellAtTen)).as("no bid").isNull();
        bestPrices.update(INSTRUMENT, 10 * TICK, 0L);
        assertThat(validate(sellAtTen)).isEqualTo("PDI sell would aggress into resting bid");
        assertThat(validate(order(Side.SELL, OrderType.LIMIT, 0, 11 * TICK, 10, 0L, 0L, ExecInstFlags.PDI)))
                .as("above the bid").isNull();
        assertThat(validate(order(Side.BUY, OrderType.LIMIT, 0, 10 * TICK, 10, 0L, 0L, ExecInstFlags.PDI)))
                .as("a buy with no ask").isNull();
    }

    @Test
    @DisplayName("a PDI order without a price is not judged against the book")
    void aPdiOrderWithoutAPriceIsNotJudgedAgainstTheBook() {
        bestPrices.update(INSTRUMENT, 10 * TICK, 11 * TICK);
        assertThat(validate(order(Side.BUY, OrderType.LIMIT, 0, 0L, 10, 0L, 0L, ExecInstFlags.PDI)))
                .as("refused later for its missing price, not for PDI").isEqualTo("Price required for this order type");
    }

    // ----------------------------------------------------- price and quantity

    @Test
    @DisplayName("an order type the venue does not know needs no price")
    void anUnknownOrderTypeNeedsNoPrice() {
        assertThat(validate(new OrderContext((1L << 48) | 1L, "ORD-1", INSTRUMENT, 1, Side.BUY.wireValue(), 99, 0,
                0L, 10, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0))).isNull();
    }

    @Test
    @DisplayName("MinQty is refused on market and FOK orders and taken on a limit")
    void minQtyIsRefusedOnMarketAndFokOrders() {
        assertThat(validate(order(Side.BUY, OrderType.MARKET, 3, 0L, 10, 0L, 5L, 0)))
                .isEqualTo("MinQty not permitted for market orders");
        assertThat(validate(order(Side.BUY, OrderType.FOK, 4, 10 * TICK, 10, 0L, 5L, 0)))
                .isEqualTo("MinQty not permitted for FOK orders");
        assertThat(validate(order(Side.BUY, OrderType.LIMIT, 0, 10 * TICK, 10, 0L, 5L, 0))).isNull();
    }

    @Test
    @DisplayName("MaxFloor is refused on market IOC and FOK orders and taken on a limit")
    void maxFloorIsRefusedOnOrdersThatCannotRest() {
        assertThat(validate(order(Side.BUY, OrderType.MARKET, 3, 0L, 10, 5L, 0L, 0)))
                .isEqualTo("MaxFloor not permitted for market orders");
        assertThat(validate(order(Side.BUY, OrderType.IOC, 3, 10 * TICK, 10, 5L, 0L, 0)))
                .isEqualTo("MaxFloor not permitted for IOC orders");
        assertThat(validate(order(Side.BUY, OrderType.FOK, 4, 10 * TICK, 10, 5L, 0L, 0)))
                .isEqualTo("MaxFloor not permitted for FOK orders");
        assertThat(validate(order(Side.BUY, OrderType.LIMIT, 0, 10 * TICK, 10, 5L, 0L, 0)))
                .as("no minimum display quantity").isNull();
        instruments.applyInstrumentCreated(new Instrument(INSTRUMENT, "AAPL", TICK, 0, 0, 1, 0, TradingMode.ORDER,
                0, 0, false, null, 0, 5L, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        assertThat(validate(order(Side.BUY, OrderType.LIMIT, 0, 10 * TICK, 10, 5L, 0L, 0)))
                .as("at the minimum").isNull();
        assertThat(validate(order(Side.BUY, OrderType.LIMIT, 0, 10 * TICK, 10, 4L, 0L, 0)))
                .isEqualTo("DisplayQty below minimum");
    }

    // ---------------------------------------------------------------- limits

    @Test
    @DisplayName("a market order with no reference price is refused by the firm exposure limit alone")
    void aMarketOrderWithNoReferenceIsRefusedByTheFirmExposureLimit() {
        limits(new RiskConfig(-1, -1, -1, -1, -1, -1, 1_000_000L, -1));
        assertThat(validator.validate(order(Side.BUY, OrderType.MARKET, 3, 0L, 10, 0L, 0L, 0), INSTRUMENT, null,
                "D", FIRM, "SENDER", 0, now())).isEqualTo(PreTradeValidator.MARKET_ORDER_NO_REFERENCE_PRICE);
        assertThat(validator.lastFirmExposureChanged()).isFalse();
    }

    @Test
    @DisplayName("a firm without a firm exposure limit is not counted")
    void aFirmWithoutAFirmExposureLimitIsNotCounted() {
        assertThat(validator.validate(limit(Side.BUY, 10 * TICK, 10), INSTRUMENT, null, "D", FIRM, "SENDER", 0,
                now())).isNull();
        assertThat(validator.lastFirmExposureChanged()).isFalse();
    }

    @Test
    @DisplayName("each position limit alone is enough to check the position")
    void eachPositionLimitAloneIsEnoughToCheckThePosition() {
        limits(new RiskConfig(-1, 5, -1, -1, -1, -1, -1, -1));
        assertThat(validate(limit(Side.SELL, 10 * TICK, 6))).as("net short 6 over 5")
                .isEqualTo(PreTradeValidator.POSITION_LIMIT_EXCEEDED);
        limits(new RiskConfig(-1, -1, 5, -1, -1, -1, -1, -1));
        assertThat(validate(limit(Side.BUY, 10 * TICK, 6))).as("gross 6 over 5")
                .isEqualTo(PreTradeValidator.POSITION_LIMIT_EXCEEDED);
        assertThat(validate(limit(Side.BUY, 10 * TICK, 5))).isNull();
    }

    // ------------------------------------------------------------------- RFQ

    @Test
    @DisplayName("an RFQ request is refused for a suspended firm a closed market or an instrument out of continuous")
    void anRfqRequestIsRefusedOutsideItsConditions() {
        instruments.applyInstrumentCreated(new Instrument(INSTRUMENT, "AAPL", TICK, 0, 0, 1, 0, TradingMode.BOTH,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        assertThat(validator.validateRfqQuoteRequest(INSTRUMENT, 1, 0, "SENDER")).isNull();
        assertThat(validator.validateRfqQuoteRequest(99, 1, 0, 0)).as("an unknown instrument is not judged here")
                .isEqualTo("Instrument not available for RFQ: CLOSED");
        membership.applyFirmCreated(new Firm(FIRM, "Firm", false, true, 0L, 0L), Principal.SYSTEM);
        assertThat(validator.validateRfqQuoteRequest(INSTRUMENT, 1, FIRM, 0)).isEqualTo("Firm suspended");
        states.setState(INSTRUMENT, TradingState.HALTED);
        assertThat(validator.validateRfqQuoteRequest(INSTRUMENT, 1, 0, 0))
                .isEqualTo("Instrument not available for RFQ: HALTED");
        states.setState(INSTRUMENT, TradingState.CONTINUOUS);
        market.close();
        assertThat(validator.validateRfqQuoteRequest(INSTRUMENT, 1, 0, 0)).isEqualTo("Market is not open");
    }

    // --------------------------------------------------- market reference

    @Test
    @DisplayName("a market buy's reference falls back to the best ask when the collar's last trade is missing")
    void aMarketBuysReferenceFallsBackToTheBestAsk() {
        validator.setMarketOrderCollar(collar(1_000, true));
        assertThat(validator.marketReferencePrice(INSTRUMENT, Side.BUY.wireValue()))
                .as("no reference at all").isZero();
        bestPrices.update(INSTRUMENT, 0L, 100_000L);
        assertThat(validator.marketReferencePrice(INSTRUMENT, Side.BUY.wireValue()))
                .as("the ask plus 10%").isEqualTo(110_000L);
        bestPrices.update(INSTRUMENT, 0L, Long.MAX_VALUE / 10);
        assertThat(validator.marketReferencePrice(INSTRUMENT, Side.BUY.wireValue()))
                .as("a band too wide to hold saturates").isEqualTo(Long.MAX_VALUE);
    }

    // --------------------------------------------------------------- helpers

    private void instrument(final boolean halted, final boolean suspended, final long minPrice, final long maxPrice) {
        instruments.applyInstrumentCreated(new Instrument(INSTRUMENT, "AAPL", TICK, minPrice, maxPrice, 1, 0,
                TradingMode.ORDER, 0, 0, false, null, 0, 0, halted, suspended, "DEFAULT", 0, 0), Principal.SYSTEM);
    }

    private void limits(final RiskConfig risk) {
        for (final LimitType type : LimitType.values()) {
            config.applyReplayed(Objects.requireNonNull(RiskKeys.BY_LIMIT_TYPE.get(type)), risk.limitFor(type));
        }
    }

    private static PegConfig pegs(final UnavailableRefAction unavailable) {
        return new PegConfig(true, Set.of(PegType.MID_PEG.wireValue(), PegType.LAST_PEG.wireValue()),
                OffsetMode.ANY_OFFSET, unavailable, NonContPhaseAction.HOLD_DORMANT, 8);
    }

    private static MarketOrderCollar collar(final int widthBps, final boolean lastTradeFirst) {
        return new MarketOrderCollar() {
            @Override
            public int widthBps() {
                return widthBps;
            }

            @Override
            public boolean referenceIsLastTrade() {
                return lastTradeFirst;
            }
        };
    }

    private static OrderContext peg(final PegType type, final long pegLimitPrice) {
        return new OrderContext((1L << 48) | 1L, "ORD-1", INSTRUMENT, 1, Side.BUY.wireValue(),
                OrderType.LIMIT.wireValue(), 0, 10 * TICK, 10, 0L, 0L, 1, 0, 0L, 0L, null, 0L, type.wireValue(), 0,
                pegLimitPrice, 0);
    }

    private static OrderContext limit(final Side side, final long price, final long qty) {
        return order(side, OrderType.LIMIT, 0, price, qty, 0L, 0L, 0);
    }

    private static OrderContext order(final Side side, final OrderType type, final int tif, final long price,
            final long qty, final long displayQty, final long minQty, final int execInst) {
        return new OrderContext((1L << 48) | 1L, "ORD-1", INSTRUMENT, 1, side.wireValue(), type.wireValue(), tif,
                price, qty, displayQty, minQty, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, execInst);
    }

    private @Nullable String validate(final OrderContext ctx) {
        return validator.validate(ctx, INSTRUMENT, null, "D", 0, "SENDER", 0, now());
    }

    private static long now() {
        return System.currentTimeMillis();
    }
}
