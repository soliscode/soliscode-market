package com.soliscode.market.session;

import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 025 peg-order pre-trade validation tests (steps 1a/5a/6a/8a/9a/9b/10a/11a).
@Tag("unit")
class PegPreTradeValidatorTest {

    // Session / instrument IDs used throughout
    private static final int INSTRUMENT_ID = 1;
    private static final int SESSION_ID = 1;

    private InMemoryInstrumentService instrumentService;
    private BestPriceCache bestPriceCache;
    private SessionTradingStateCache tradingStateCache;
    private PreTradeValidator validator;

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        registerInstrument();

        bestPriceCache = new BestPriceCache(16);
        tradingStateCache = new SessionTradingStateCache();
        tradingStateCache.setState(SESSION_ID, TradingState.CONTINUOUS);

        MarketStateManager marketStateManager = new MarketStateManager();
        marketStateManager.open();

        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(SESSION_ID, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        validator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), bestPriceCache,
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                60_000L, 5_000L, 10_000);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private void registerInstrument() {
        instrumentService.applyInstrumentCreated(
                new Instrument(INSTRUMENT_ID, "AAPL", 100, 0, 0, 1, 0,
                        TradingMode.ORDER, 0, 0, false, null, 0, 0,
                        false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
    }

    /** Minimal BID_PEG limit order: side=BUY, GTC, price=10000, qty=100, no offset, no cap. */
    private OrderContext pegOrder(final byte pegType, final int tif, final int orderType,
                                  final int pegOffset, final long pegLimitPrice) {
        return new OrderContext(
                (1L << 48) | INSTRUMENT_ID, "ORD-001", INSTRUMENT_ID, SESSION_ID,
                Side.BUY.wireValue(), orderType, tif,
                10000L, 100L, 0L, 0L, 0, 0,
                0L, 0L, null, 0L,
                pegType, pegOffset, pegLimitPrice, 0);
    }

    /** BID_PEG, GTC, LIMIT order — the "happy path" template. */
    private OrderContext defaultPegOrder() {
        return pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 0L);
    }

    private @Nullable String validate(final OrderContext ctx) {
        return validator.validate(ctx, INSTRUMENT_ID, null, "D", 0, "SENDER", 0,
                System.currentTimeMillis());
    }

    /** Build a fully-enabled PegConfig with only the specified types. */
    private PegConfig enabledConfig(final Set<Byte> enabledTypes,
                                     final OffsetMode offsetMode,
                                     final UnavailableRefAction unavailableRefAction,
                                     final NonContPhaseAction nonContPhaseAction) {
        return new PegConfig(true, enabledTypes, offsetMode,
                unavailableRefAction, nonContPhaseAction, 8);
    }

    // -------------------------------------------------------------------------
    // Step 1a — peg globally disabled
    // -------------------------------------------------------------------------

    // AC-PEG-01
    @Test
    @DisplayName("step 1 a should reject peg order when peg globally disabled")
    void step1aShouldRejectPegOrderWhenPegGloballyDisabled() {
        // PegConfig is DISABLED by default; do NOT call setPegConfig
        OrderContext ctx = defaultPegOrder();
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("peg");
    }

    // AC-PEG-02
    @Test
    @DisplayName("step 1 a should accept non peg order when peg globally disabled")
    void step1aShouldAcceptNonPegOrderWhenPegGloballyDisabled() {
        // A plain limit order with pegType=NONE must not be rejected for the peg check
        OrderContext ctx = new OrderContext(
                (1L << 48) | INSTRUMENT_ID, "ORD-002", INSTRUMENT_ID, SESSION_ID,
                Side.BUY.wireValue(), OrderType.LIMIT.wireValue(),
                TimeInForce.GTC.wireValue(),
                10000L, 100L, 0L, 0L, 0, 0,
                0L, 0L, null, 0L,
                PegType.NONE.wireValue(), 0, 0L, 0);
        // No peg config needed; validator uses PegConfig.DISABLED
        assertThat(validate(ctx)).isNull();
    }

    // -------------------------------------------------------------------------
    // Step 5a — peg + IOC/FOK
    // -------------------------------------------------------------------------

    // AC-PEG-05
    @Test
    @DisplayName("step 5 a should reject peg order with ioc")
    void step5aShouldRejectPegOrderWithIoc() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.IOC.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 0L);
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("peg");
    }

    // AC-PEG-06
    @Test
    @DisplayName("step 5 a should reject peg order with fok")
    void step5aShouldRejectPegOrderWithFok() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.FOK.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 0L);
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("peg");
    }

    // AC-PEG-07
    @Test
    @DisplayName("step 5 a should pass peg order with gtc")
    void step5aShouldPassPegOrderWithGtc() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 0L);
        // Should not be rejected at step 5a
        assertThat(validate(ctx)).isNull();
    }

    // -------------------------------------------------------------------------
    // Step 6a — peg + unsupported order types
    // -------------------------------------------------------------------------

    // AC-PEG-10
    @Test
    @DisplayName("step 6 a should reject peg order with market order type")
    void step6aShouldRejectPegOrderWithMarketOrderType() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.MARKET.wireValue(),  // wireValue = 1
                0, 0L);
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("order type");
    }

    // AC-PEG-11
    @Test
    @DisplayName("step 6 a should reject peg order with stop order type")
    void step6aShouldRejectPegOrderWithStopOrderType() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.STOP.wireValue(),  // wireValue = 4
                0, 0L);
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("order type");
    }

    // AC-PEG-12
    @Test
    @DisplayName("step 6 a should reject peg order with stop limit order type")
    void step6aShouldRejectPegOrderWithStopLimitOrderType() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.STOP_LIMIT.wireValue(),  // wireValue = 5
                0, 0L);
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("order type");
    }

    // AC-PEG-13
    @Test
    @DisplayName("step 6 a should pass peg order with limit order type")
    void step6aShouldPassPegOrderWithLimitOrderType() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),  // wireValue = 0
                0, 0L);
        assertThat(validate(ctx)).isNull();
    }

    // -------------------------------------------------------------------------
    // Step 8a — peg type not in enabled-types set
    // -------------------------------------------------------------------------

    // AC-PEG-20
    @Test
    @DisplayName("step 8 a should reject when peg type not in enabled set")
    void step8aShouldRejectWhenPegTypeNotInEnabledSet() {
        // Only BID_PEG enabled; order uses MID_PEG
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.MID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 0L);
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("peg type");
    }

    // AC-PEG-21
    @Test
    @DisplayName("step 8 a should pass when peg type is in enabled set")
    void step8aShouldPassWhenPegTypeIsInEnabledSet() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue(), PegType.MID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.MID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 0L);
        assertThat(validate(ctx)).isNull();
    }

    // -------------------------------------------------------------------------
    // Step 9a — non-continuous phase action
    // -------------------------------------------------------------------------

    // AC-PEG-25
    @Test
    @DisplayName("step 9 a should reject peg order in non continuous phase when action is reject")
    void step9aShouldRejectPegOrderInNonContinuousPhaseWhenActionIsReject() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.REJECT));
        // Set instrument into a non-continuous phase
        tradingStateCache.setState(SESSION_ID, TradingState.OPENING_AUCTION);

        OrderContext ctx = defaultPegOrder();
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("phase");
    }

    // AC-PEG-26
    @Test
    @DisplayName("step 9 a should pass peg order in non continuous phase when action is hold dormant")
    void step9aShouldPassPegOrderInNonContinuousPhaseWhenActionIsHoldDormant() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);
        tradingStateCache.setState(SESSION_ID, TradingState.OPENING_AUCTION);

        OrderContext ctx = defaultPegOrder();
        assertThat(validate(ctx)).isNull();
    }

    // -------------------------------------------------------------------------
    // Step 9b — unavailable reference price action
    // -------------------------------------------------------------------------

    // AC-PEG-30
    @Test
    @DisplayName("step 9 b should reject peg order when ref price unavailable and action is reject")
    void step9bShouldRejectPegOrderWhenRefPriceUnavailableAndActionIsReject() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.REJECT,
                NonContPhaseAction.HOLD_DORMANT));
        // Do NOT update bestPriceCache so prices remain unavailable

        OrderContext ctx = defaultPegOrder();
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("reference price");
    }

    // AC-PEG-31
    @Test
    @DisplayName("step 9 b should pass peg order when ref price unavailable and action is accept and hold")
    void step9bShouldPassPegOrderWhenRefPriceUnavailableAndActionIsAcceptAndHold() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        // Do NOT update bestPriceCache — prices unavailable, but action is ACCEPT_AND_HOLD

        OrderContext ctx = defaultPegOrder();
        assertThat(validate(ctx)).isNull();
    }

    // AC-PEG-32
    @Test
    @DisplayName("step 9 b should pass peg order when ref price available and action is reject")
    void step9bShouldPassPegOrderWhenRefPriceAvailableAndActionIsReject() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.REJECT,
                NonContPhaseAction.HOLD_DORMANT));
        // BID_PEG requires bestBid > 0
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 0L);

        OrderContext ctx = defaultPegOrder();
        assertThat(validate(ctx)).isNull();
    }

    // -------------------------------------------------------------------------
    // Step 10a — peg offset mode
    // -------------------------------------------------------------------------

    // AC-PEG-40
    @Test
    @DisplayName("step 10 a should reject when no offset mode and non zero offset")
    void step10aShouldRejectWhenNoOffsetModeAndNonZeroOffset() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.NO_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                5, 0L);  // non-zero offset
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("offset");
    }

    // AC-PEG-41
    @Test
    @DisplayName("step 10 a should pass when no offset mode and zero offset")
    void step10aShouldPassWhenNoOffsetModeAndZeroOffset() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.NO_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 0L);  // zero offset
        assertThat(validate(ctx)).isNull();
    }

    // AC-PEG-42
    @Test
    @DisplayName("step 10 a should reject when positive only mode and negative offset")
    void step10aShouldRejectWhenPositiveOnlyModeAndNegativeOffset() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.POSITIVE_ONLY,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                -3, 0L);  // negative offset
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("offset");
    }

    // AC-PEG-43
    @Test
    @DisplayName("step 10 a should pass when positive only mode and positive offset")
    void step10aShouldPassWhenPositiveOnlyModeAndPositiveOffset() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.POSITIVE_ONLY,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                3, 0L);  // positive offset
        assertThat(validate(ctx)).isNull();
    }

    // AC-PEG-44
    @Test
    @DisplayName("step 10 a should pass when any offset mode and negative offset")
    void step10aShouldPassWhenAnyOffsetModeAndNegativeOffset() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                -5, 0L);  // negative offset
        assertThat(validate(ctx)).isNull();
    }

    // AC-PEG-45
    @Test
    @DisplayName("step 10 a should pass when any offset mode and positive offset")
    void step10aShouldPassWhenAnyOffsetModeAndPositiveOffset() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                5, 0L);  // positive offset
        assertThat(validate(ctx)).isNull();
    }

    // -------------------------------------------------------------------------
    // Step 11a — peg limit price (cap) validation
    // -------------------------------------------------------------------------

    // AC-PEG-50
    @Test
    @DisplayName("step 11 a should reject when peg limit price not multiple of tick size")
    void step11aShouldRejectWhenPegLimitPriceNotMultipleOfTickSize() {
        // Instrument has tickSize=100; peg limit price 10050 is not a multiple
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 10050L);  // not a multiple of tickSize=100
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("tick size");
    }

    // AC-PEG-51
    @Test
    @DisplayName("step 11 a should pass when peg limit price is multiple of tick size")
    void step11aShouldPassWhenPegLimitPriceIsMultipleOfTickSize() {
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 10100L);  // multiple of tickSize=100
        assertThat(validate(ctx)).isNull();
    }

    // AC-PEG-52
    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("step 11 a should reject when peg limit price below min price")
    void step11aShouldRejectWhenPegLimitPriceBelowMinPrice() {
        // Re-register instrument with minPrice=5000
        instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(INSTRUMENT_ID, "AAPL", 100, 5000L, 200000L, 1, 0,
                        TradingMode.ORDER, 0, 0, false, null, 0, 0,
                        false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        MarketStateManager marketStateManager = new MarketStateManager();
        marketStateManager.open();
        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(SESSION_ID, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        validator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), bestPriceCache,
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                60_000L, 5_000L, 10_000);
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        // pegLimitPrice=4900 is below minPrice=5000
        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 4900L);
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("minimum");
    }

    // AC-PEG-53
    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("step 11 a should reject when peg limit price above max price")
    void step11aShouldRejectWhenPegLimitPriceAboveMaxPrice() {
        // Re-register instrument with maxPrice=200000
        instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(INSTRUMENT_ID, "AAPL", 100, 5000L, 200000L, 1, 0,
                        TradingMode.ORDER, 0, 0, false, null, 0, 0,
                        false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        MarketStateManager marketStateManager = new MarketStateManager();
        marketStateManager.open();
        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(SESSION_ID, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        validator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), bestPriceCache,
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                60_000L, 5_000L, 10_000);
        validator.setPegConfig(enabledConfig(
                Set.of(PegType.BID_PEG.wireValue()),
                OffsetMode.ANY_OFFSET,
                UnavailableRefAction.ACCEPT_AND_HOLD,
                NonContPhaseAction.HOLD_DORMANT));
        bestPriceCache.update(INSTRUMENT_ID, 9900L, 10100L);

        // pegLimitPrice=300000 is above maxPrice=200000
        OrderContext ctx = pegOrder(PegType.BID_PEG.wireValue(),
                TimeInForce.GTC.wireValue(),
                OrderType.LIMIT.wireValue(),
                0, 300000L);
        String result = validate(ctx);
        assertThat(result).isNotNull().containsIgnoringCase("maximum");
    }
}
