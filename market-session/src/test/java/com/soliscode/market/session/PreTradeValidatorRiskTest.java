package com.soliscode.market.session;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Notional;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// PreTradeValidator steps 23-26: notional cap (N-1), open exposure (N-2), firm exposure (N-2F),
/// position limit (N-3), daily volume (N-4).
///
/// AC-018-*, AC-PT-54 through AC-PT-80.
@Tag("unit")
class PreTradeValidatorRiskTest {

    /// A price of 1.00: an order of N costs N × 10,000 in notional units (currency × 10,000).
    private static final long ONE = PriceScale.UNIT;
    private static final long ORDER_ID = (1L << 48) | 1L;
    private static final int FIRM = 10;

    private InMemoryInstrumentService instrumentService;
    private PositionStore positionStore;
    private DailyVolumeStore dailyVolumeStore;
    private OpenOrderTrackers openOrderTracker;
    private FirmOpenOrderTracker firmOpenOrderTracker;
    private LimitResolver limitResolver = makeLimitResolver(new RiskConfig(-1, -1, -1, -1, -1, -1, -1, -1));

    @BeforeEach
    void setUp() {
        instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER, 0, 0, false, null, 0, 0,
                        false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        positionStore = new PositionStore();
        dailyVolumeStore = new DailyVolumeStore();
        // unlimited by default
        openOrderTracker = new OpenOrderTrackers(-1);
        firmOpenOrderTracker = new FirmOpenOrderTracker(Map.of(10, 10_000_000L));
    }

    private PreTradeValidator makeValidator(final RiskConfig riskConfig) {
        MarketStateManager marketStateManager = new MarketStateManager();
        marketStateManager.open();
        SessionTradingStateCache tradingStateCache = new SessionTradingStateCache();
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        limitResolver = makeLimitResolver(riskConfig);

        return new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                positionStore, dailyVolumeStore, openOrderTracker, firmOpenOrderTracker, limitResolver,
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
    }

    private OrderContext buyOrder(final long price, final long qty) {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                Side.BUY.wireValue(), OrderType.LIMIT.wireValue(), 0,
                price, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private OrderContext buyOrderWithFirm(final long price, final long qty, final int firmId) {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                Side.BUY.wireValue(), OrderType.LIMIT.wireValue(), 0,
                price, qty, 0L, 0L, 1, firmId, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private OrderContext sellOrder(final long price, final long qty) {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                Side.SELL.wireValue(), OrderType.LIMIT.wireValue(), 0,
                price, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private @Nullable String validate(final PreTradeValidator validator, final OrderContext ctx, final int firmId) {
        return validator.validate(ctx, 1, null, "D", firmId, "SENDER", 0, System.currentTimeMillis());
    }

    // --- Step 23: N-1 notional cap ---

    @Test
    @DisplayName("should reject when order notional exceeds limit N1")
    void shouldRejectWhenOrderNotionalExceedsLimitN1() {
        // maxOrderNotional = 1,000,000 (price * qty must be <= this)
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, -1, -1, 1_000_000L);
        PreTradeValidator validator = makeValidator(config);

        // price=1.00, qty=200 => notional = 2,000,000 > 1,000,000
        String result = validate(validator, buyOrder(ONE, 200L), 0);
        assertThat(result).contains("Order notional exceeds maximum");
    }

    @Test
    @DisplayName("should accept when order notional within limit N1")
    void shouldAcceptWhenOrderNotionalWithinLimitN1() {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, -1, -1, 1_000_000L);
        PreTradeValidator validator = makeValidator(config);

        // price=1.00, qty=50 => notional = 500,000 <= 1,000,000
        String result = validate(validator, buyOrder(ONE, 50L), 0);
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("should skip N1 when limit not configured")
    void shouldSkipN1WhenLimitNotConfigured() {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, -1, -1, -1);
        PreTradeValidator validator = makeValidator(config);

        // Very large order should pass when limit is -1
        String result = validate(validator, buyOrder(10L * ONE, 100_000L), 0);
        assertThat(result).isNull();
    }

    // --- Step 24: N-2 open exposure ---

    @Test
    @DisplayName("should reject when open exposure limit exceeded N2")
    void shouldRejectWhenOpenExposureLimitExceededN2() {
        // maxOpenExposure = 500,000
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, 500_000L, -1, -1);
        // Pre-set existing exposure
        openOrderTracker = new OpenOrderTrackers(500_000L);
        openOrderTracker.tryAddOrder(1, 1L, 400_000L);
        PreTradeValidator validator = makeValidatorWithTracker(config, openOrderTracker);

        // New order notional = 1.00 * 20 (x 10,000) = 200_000; projected = 400_000 + 200_000 = 600,000 > 500,000
        String result = validate(validator, buyOrder(ONE, 20L), 0);
        assertThat(result).contains("Open exposure limit exceeded");
    }

    @Test
    @DisplayName("should accept when open exposure within limit N2")
    void shouldAcceptWhenOpenExposureWithinLimitN2() {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, 500_000L, -1, -1);
        openOrderTracker = new OpenOrderTrackers(500_000L);
        openOrderTracker.tryAddOrder(1, 1L, 200_000L);
        PreTradeValidator validator = makeValidatorWithTracker(config, openOrderTracker);

        // New order notional = 1.00 * 20 (x 10,000) = 200_000; projected = 200_000 + 200_000 = 400,000 <= 500,000
        String result = validate(validator, buyOrder(ONE, 20L), 0);
        assertThat(result).isNull();
    }

    // --- Step 24a: N-2F firm open exposure ---

    @Test
    @DisplayName("should reject when firm exposure limit exceeded N2F")
    void shouldRejectWhenFirmExposureLimitExceededN2F() {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, -1, 1_000_000L, -1);
        // Pre-load firm exposure
        firmOpenOrderTracker = new FirmOpenOrderTracker(Map.of(10, 1_000_000L));
        firmOpenOrderTracker.tryAddOrder(10, 77L, 900_000L);
        PreTradeValidator validator = makeValidatorWithFirmTracker(config, firmOpenOrderTracker);

        // New order notional = 1.00 * 20 (x 10,000) = 200,000 would breach 1M limit
        String result = validate(validator, buyOrderWithFirm(ONE, 20L, 10), 10);
        assertThat(result).contains("Firm open exposure limit exceeded");
    }

    @Test
    @DisplayName("should accept when firm exposure within limit N2F")
    void shouldAcceptWhenFirmExposureWithinLimitN2F() {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, -1, 1_000_000L, -1);
        firmOpenOrderTracker = new FirmOpenOrderTracker(Map.of(10, 1_000_000L));
        firmOpenOrderTracker.tryAddOrder(10, 77L, 500_000L);
        PreTradeValidator validator = makeValidatorWithFirmTracker(config, firmOpenOrderTracker);

        // New order notional = 1.00 * 20 (x 10,000) = 200,000; total = 700,000 <= 1M
        String result = validate(validator, buyOrderWithFirm(ONE, 20L, 10), 10);
        assertThat(result).isNull();
    }

    // --- T-0221: a cancel/replace changes the open exposure by the difference ---

    private PreTradeValidator exposureValidator(final long sessionLimit, final long firmLimit,
                                                final RiskConfig config) {
        openOrderTracker = new OpenOrderTrackers(sessionLimit);
        firmOpenOrderTracker = new FirmOpenOrderTracker(Map.of(FIRM, firmLimit));
        return makeValidator(config);
    }

    private @Nullable String replace(final PreTradeValidator validator, final long price, final long qty) {
        return validator.validate(buyOrderWithFirm(price, qty, FIRM), 1, null, "G", FIRM, "SENDER", 0,
                System.currentTimeMillis());
    }

    private void assertExposure(final long expected) {
        assertThat(openOrderTracker.exposureOf(1)).as("session open exposure").isEqualTo(expected);
        assertThat(firmOpenOrderTracker.exposureOf(FIRM)).as("firm open exposure").isEqualTo(expected);
    }

    @Test
    @DisplayName("replaces of one order then its cancel leave session and firm exposure at zero")
    void replacesOfOneOrderThenItsCancelLeaveSessionAndFirmExposureAtZero() {
        PreTradeValidator validator = exposureValidator(100_000_000L, 100_000_000L,
                new RiskConfig(-1, -1, -1, -1, -1, 100_000_000L, 100_000_000L, -1));

        assertThat(validate(validator, buyOrderWithFirm(ONE, 20L, FIRM), FIRM)).isNull();
        assertExposure(200_000L);

        // Before T-0221 each of these left the previous notional counted as well.
        for (int i = 1; i <= 5; i++) {
            long cents = 100L + i;
            long price = cents * ONE / 100L;
            long qty = 20L + i;
            assertThat(replace(validator, price, qty)).as("replace %d", i).isNull();
            assertExposure(cents * qty * Notional.CURRENCY_SCALE / 100L);
        }
        assertThat(openOrderTracker.ordersTracked()).isEqualTo(1);

        new ExposureReleaseHandler(openOrderTracker, firmOpenOrderTracker).releaseOrder(ORDER_ID);
        assertExposure(0L);
        assertThat(openOrderTracker.ordersTracked()).isZero();
    }

    @Test
    @DisplayName("replace is checked against the limit on the difference")
    void replaceIsCheckedAgainstTheLimitOnTheDifference() {
        PreTradeValidator validator = exposureValidator(500_000L, 500_000L,
                new RiskConfig(-1, -1, -1, -1, -1, 500_000L, 500_000L, -1));
        assertThat(validate(validator, buyOrderWithFirm(ONE, 40L, FIRM), FIRM)).isNull();
        assertExposure(400_000L);

        // 400,000 -> 450,000 adds 50,000: within the limit. (Counted as a second order it
        // would have been 850,000 and rejected.)
        assertThat(replace(validator, ONE, 45L)).isNull();
        assertExposure(450_000L);

        // 450,000 -> 600,000 would breach it: rejected, and nothing changes.
        assertThat(replace(validator, ONE, 60L)).isEqualTo("Open exposure limit exceeded");
        assertExposure(450_000L);

        // A reduction is always accepted.
        assertThat(replace(validator, ONE, 10L)).isNull();
        assertExposure(100_000L);
    }

    @Test
    @DisplayName("replace rejected on the firm limit leaves the session exposure as it was")
    void replaceRejectedOnTheFirmLimitLeavesTheSessionExposureAsItWas() {
        PreTradeValidator validator = exposureValidator(10_000_000L, 500_000L,
                new RiskConfig(-1, -1, -1, -1, -1, 10_000_000L, 500_000L, -1));
        assertThat(validate(validator, buyOrderWithFirm(ONE, 40L, FIRM), FIRM)).isNull();

        assertThat(replace(validator, ONE, 60L)).isEqualTo("Firm open exposure limit exceeded");

        assertExposure(400_000L);
        assertThat(validator.lastSessionExposureChanged()).isFalse();
        assertThat(validator.lastFirmExposureChanged()).isFalse();
    }

    @Test
    @DisplayName("replace at the resting order limit is not counted as another order")
    void replaceAtTheRestingOrderLimitIsNotCountedAsAnotherOrder() {
        openOrderTracker = new OpenOrderTrackers(100_000_000L);
        firmOpenOrderTracker = new FirmOpenOrderTracker(Map.of(FIRM, 100_000_000L));
        PreTradeValidator validator = makeValidator(
                new RiskConfig(-1, -1, -1, -1, -1, 100_000_000L, 100_000_000L, -1));
        RestingOrderCounts counts = new RestingOrderCounts(1, 0, 0);
        validator.setRestingOrderCounts(counts);
        assertThat(validate(validator, buyOrderWithFirm(ONE, 20L, FIRM), FIRM)).isNull();

        assertThat(replace(validator, PriceScale.parse("1.01"), 20L)).isNull();
        assertThat(counts.countOfSession(1)).isEqualTo(1);
    }

    /// T-0260 (Rule R-2): a session at its resting-order limit is refused, naming the limit, and
    /// the exposure the order would have counted is given back.
    @Test
    @DisplayName("new order at the sessions resting order limit is refused and counts no exposure")
    void newOrderAtTheSessionsRestingOrderLimitIsRefusedAndCountsNoExposure() {
        PreTradeValidator validator = exposureValidator(100_000_000L, 100_000_000L,
                new RiskConfig(-1, -1, -1, -1, -1, 100_000_000L, 100_000_000L, -1));
        RestingOrderCounts counts = new RestingOrderCounts(1, 0, 0);
        counts.tryAdd(77L, 1, FIRM);
        validator.setRestingOrderCounts(counts);

        assertThat(validate(validator, buyOrderWithFirm(ONE, 20L, FIRM), FIRM))
                .isEqualTo("Maximum resting order count exceeded: session");

        assertExposure(0L);
        assertThat(counts.countOfSession(1)).isEqualTo(1);
    }

    @Test
    @DisplayName("replace rejected by a later check leaves both totals as before")
    void replaceRejectedByALaterCheckLeavesBothTotalsAsBefore() {
        // Daily quantity limit 50: the order (20) passes, a replace to 60 does not.
        PreTradeValidator validator = exposureValidator(100_000_000L, 100_000_000L,
                new RiskConfig(-1, -1, -1, 50L, -1, 100_000_000L, 100_000_000L, -1));
        assertThat(validate(validator, buyOrderWithFirm(ONE, 20L, FIRM), FIRM)).isNull();
        assertExposure(200_000L);

        assertThat(replace(validator, ONE, 60L)).isEqualTo("Daily volume limit exceeded");

        assertExposure(200_000L);
        assertThat(openOrderTracker.notionalOf(ORDER_ID)).isEqualTo(200_000L);
        assertThat(firmOpenOrderTracker.notionalOf(ORDER_ID)).isEqualTo(200_000L);
    }

    @Test
    @DisplayName("new order rejected by a later check leaves no exposure behind")
    void newOrderRejectedByALaterCheckLeavesNoExposureBehind() {
        PreTradeValidator validator = exposureValidator(100_000_000L, 100_000_000L,
                new RiskConfig(-1, -1, -1, 50L, -1, 100_000_000L, 100_000_000L, -1));

        assertThat(validate(validator, buyOrderWithFirm(ONE, 60L, FIRM), FIRM))
                .isEqualTo("Daily volume limit exceeded");

        assertExposure(0L);
        assertThat(openOrderTracker.ordersTracked()).isZero();
    }

    @Test
    @DisplayName("should skip N2F when firm id is zero")
    void shouldSkipN2FWhenFirmIdIsZero() {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, -1, 1_000_000L, -1);
        PreTradeValidator validator = makeValidator(config);

        // firmId=0 => skip firm exposure check
        String result = validate(validator, buyOrder(ONE, 200L), 0);
        assertThat(result).isNull();
    }

    // --- Step 25: N-3 position limit ---

    @Test
    @DisplayName("should reject when position limit breached N3")
    void shouldRejectWhenPositionLimitBreachedN3() {
        RiskConfig config = new RiskConfig(100L, -1, -1, -1, -1, -1, -1, -1);
        PreTradeValidator validator = makeValidator(config);
        // long=90
        positionStore.onFill(1, 1, 0, 90L);

        // Buy 20 => projected net long = 110 > 100
        String result = validate(validator, buyOrder(ONE, 20L), 0);
        assertThat(result).contains("Position limit exceeded");
    }

    @Test
    @DisplayName("should accept when within position limit N3")
    void shouldAcceptWhenWithinPositionLimitN3() {
        RiskConfig config = new RiskConfig(100L, -1, -1, -1, -1, -1, -1, -1);
        PreTradeValidator validator = makeValidator(config);
        // long=50
        positionStore.onFill(1, 1, 0, 50L);

        // Buy 20 => projected net long = 70 <= 100
        String result = validate(validator, buyOrder(ONE, 20L), 0);
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("should reject short position when exceeded N3")
    void shouldRejectShortPositionWhenExceededN3() {
        RiskConfig config = new RiskConfig(-1, 100L, -1, -1, -1, -1, -1, -1);
        PreTradeValidator validator = makeValidator(config);
        // short=90
        positionStore.onFill(1, 1, 1, 90L);

        // Sell 20 => projected net short = 110 > 100
        String result = validate(validator, sellOrder(ONE, 20L), 0);
        assertThat(result).contains("Position limit exceeded");
    }

    @Test
    @DisplayName("should skip N3 when all position limits disabled")
    void shouldSkipN3WhenAllPositionLimitsDisabled() {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, -1, -1, -1);
        PreTradeValidator validator = makeValidator(config);
        positionStore.onFill(1, 1, 0, 999_999L);

        String result = validate(validator, buyOrder(ONE, 999_999L), 0);
        assertThat(result).isNull();
    }

    // --- Step 26: N-4 daily volume ---

    @Test
    @DisplayName("should reject when daily qty exceeded N4")
    void shouldRejectWhenDailyQtyExceededN4() {
        RiskConfig config = new RiskConfig(-1, -1, -1, 100L, -1, -1, -1, -1);
        PreTradeValidator validator = makeValidator(config);
        dailyVolumeStore.onFill(1, 1, 90L, 0L);

        // Buy 20 => projected daily qty = 90 + 20 = 110 > 100
        String result = validate(validator, buyOrder(ONE, 20L), 0);
        assertThat(result).contains("Daily volume limit exceeded");
    }

    @Test
    @DisplayName("should reject when daily notional exceeded N4")
    void shouldRejectWhenDailyNotionalExceededN4() {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, 1_000_000L, -1, -1, -1);
        PreTradeValidator validator = makeValidator(config);
        dailyVolumeStore.onFill(1, 1, 0L, 900_000L);

        // Buy: price=1.00, qty=20 => notional=200_000; projected = 900_000 + 200_000 > 1M
        String result = validate(validator, buyOrder(ONE, 20L), 0);
        assertThat(result).contains("Daily volume limit exceeded");
    }

    @Test
    @DisplayName("should accept when within daily limits N4")
    void shouldAcceptWhenWithinDailyLimitsN4() {
        RiskConfig config = new RiskConfig(-1, -1, -1, 100L, 1_000_000L, -1, -1, -1);
        PreTradeValidator validator = makeValidator(config);
        dailyVolumeStore.onFill(1, 1, 50L, 250_000L);

        // Buy: qty=20, notional=10_000*20=200_000; projected qty=70<=100, notional=450_000<=1M
        String result = validate(validator, buyOrder(ONE, 20L), 0);
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("should skip N4 when daily limits disabled")
    void shouldSkipN4WhenDailyLimitsDisabled() {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, -1, -1, -1);
        PreTradeValidator validator = makeValidator(config);
        dailyVolumeStore.onFill(1, 1, 999_999L, 999_999_999L);

        String result = validate(validator, buyOrder(ONE, 20L), 0);
        assertThat(result).isNull();
    }

    // --- Backward compatibility: null stores ---

    @Test
    @DisplayName("should pass through when position store is null")
    void shouldPassThroughWhenPositionStoreIsNull() {
        RiskConfig config = new RiskConfig(100L, 100L, 100L, -1, -1, -1, -1, -1);
        PreTradeValidator validator = makeValidatorNullStores(config);

        // Even with tight position limits, null store means check is skipped
        String result = validate(validator, buyOrder(ONE, 999L), 0);
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("should pass through when daily volume store is null")
    void shouldPassThroughWhenDailyVolumeStoreIsNull() {
        RiskConfig config = new RiskConfig(-1, -1, -1, 1L, 1L, -1, -1, -1);
        PreTradeValidator validator = makeValidatorNullStores(config);

        String result = validate(validator, buyOrder(ONE, 999L), 0);
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("should pass through when open order tracker is null")
    void shouldPassThroughWhenOpenOrderTrackerIsNull() {
        RiskConfig config = new RiskConfig(-1, -1, -1, -1, -1, 1L, -1, -1);
        PreTradeValidator validator = makeValidatorNullStores(config);

        String result = validate(validator, buyOrder(ONE, 999L), 0);
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("should pass through when limit resolver is null")
    void shouldPassThroughWhenLimitResolverIsNull() {
        // Uses the older constructor that passes null for all risk stores
        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);
        SessionRegistry pr = new SessionRegistry();
        pr.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        pr.bindSessionId(1, Objects.requireNonNull(pr.get("SENDER", "TARGET")));

        PreTradeValidator validator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, pr,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);

        String result = validate(validator, buyOrder(ONE, 999L), 0);
        assertThat(result).isNull();
    }

    // --- helpers ---

    private PreTradeValidator makeValidatorWithTracker(final RiskConfig riskConfig, final OpenOrderTrackers tracker) {
        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);
        SessionRegistry pr = new SessionRegistry();
        pr.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        pr.bindSessionId(1, Objects.requireNonNull(pr.get("SENDER", "TARGET")));
        return new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, pr, new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                positionStore, dailyVolumeStore, tracker, firmOpenOrderTracker,
                makeLimitResolver(riskConfig),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
    }

    private PreTradeValidator makeValidatorWithFirmTracker(final RiskConfig riskConfig,
                                                           final FirmOpenOrderTracker firmTracker) {
        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);
        SessionRegistry pr = new SessionRegistry();
        pr.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        pr.bindSessionId(1, Objects.requireNonNull(pr.get("SENDER", "TARGET")));
        return new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, pr, new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                positionStore, dailyVolumeStore, openOrderTracker, firmTracker,
                makeLimitResolver(riskConfig),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
    }

    private static LimitResolver makeLimitResolver(final RiskConfig riskConfig) {
        InMemorySystemConfigService svc =
                new InMemorySystemConfigService();
        for (final LimitType type : LimitType.values()) {
            // applyReplayed bypasses ingress validation — preserves the
            // "-1L means no limit configured" test sentinel on risk keys
            // whose validators would reject non-positive values.
            svc.applyReplayed(Objects.requireNonNull(RiskKeys.BY_LIMIT_TYPE.get(type)),
                    riskConfig.limitFor(type));
        }
        return new LimitResolver(svc);
    }

    private PreTradeValidator makeValidatorNullStores(final RiskConfig riskConfig) {
        MarketStateManager msm = new MarketStateManager();
        msm.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);
        SessionRegistry pr = new SessionRegistry();
        pr.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        pr.bindSessionId(1, Objects.requireNonNull(pr.get("SENDER", "TARGET")));
        return new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                msm, tc, pr, new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                null, null, null, null, makeLimitResolver(riskConfig),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
    }
}
