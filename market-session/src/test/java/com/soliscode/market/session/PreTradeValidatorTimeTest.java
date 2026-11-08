package com.soliscode.market.session;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-PT-15 through AC-PT-20, AC-PT-46, AC-PT-47: time rules T-1 through T-4.
@Tag("unit")
class PreTradeValidatorTimeTest {

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    // 2026-01-05 10:00 in New York.
    private static final Instant NOW = Instant.parse("2026-01-05T15:00:00Z");

    private MarketStateManager marketStateManager;
    private PreTradeValidator validatorWithStaleness;
    private PreTradeValidator validatorNoStaleness;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        marketStateManager = new MarketStateManager();
        marketStateManager.open();
        SessionTradingStateCache tradingStateCache = new SessionTradingStateCache();
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        validatorWithStaleness = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                5_000L, 5_000L, 10_000);

        validatorNoStaleness = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                Long.MAX_VALUE, Long.MAX_VALUE, 10_000);
    }

    private OrderContext ctx() {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                0, 0, 0, 10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private OrderContext gtdCtx(final long gtdExpireAt) {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                0, 0, TimeInForce.GTD.wireValue(),
                10000L, 100L, 0L, 0L, 0, 0, gtdExpireAt, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    // AC-PT-15: T-1 stale TransactTime
    @Test
    @DisplayName("should reject when transact time is too stale")
    void shouldRejectWhenTransactTimeIsTooStale() {
        long staleTime = System.currentTimeMillis() - 10_000L;
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, staleTime);
        assertThat(result).contains("too old");
    }

    // AC-PT-16: T-1 within threshold
    @Test
    @DisplayName("should accept when transact time is within staleness threshold")
    void shouldAcceptWhenTransactTimeIsWithinStalenessThreshold() {
        long recentTime = System.currentTimeMillis() - 1_000L;
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, recentTime);
        assertThat(result).isNull();
    }

    // AC-PT-46: T-2 future skew
    @Test
    @DisplayName("should reject when transact time is too far in future")
    void shouldRejectWhenTransactTimeIsTooFarInFuture() {
        long futureTime = System.currentTimeMillis() + 10_000L;
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, futureTime);
        assertThat(result).contains("future");
    }

    // AC-PT-47: slight future within tolerance
    @Test
    @DisplayName("should accept when transact time is slightly in future")
    void shouldAcceptWhenTransactTimeIsSlightlyInFuture() {
        long slightFuture = System.currentTimeMillis() + 1_000L;
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, slightFuture);
        assertThat(result).isNull();
    }

    // TransactTime not configured
    @Test
    @DisplayName("should skip transact time check when not configured")
    void shouldSkipTransactTimeCheckWhenNotConfigured() {
        long staleTime = System.currentTimeMillis() - 100_000L;
        String result = validatorNoStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, staleTime);
        assertThat(result).isNull();
    }

    // --- T-3: Trading hours ---

    // AC-PT-17
    @Test
    @DisplayName("should reject when outside trading hours")
    void shouldRejectWhenOutsideTradingHours() {
        marketStateManager.close();
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("not open");
    }

    // AC-PT-18
    @Test
    @DisplayName("should accept cancel when outside trading hours")
    void shouldAcceptCancelWhenOutsideTradingHours() {
        marketStateManager.close();
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "F", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("should accept new order when within trading hours")
    void shouldAcceptNewOrderWhenWithinTradingHours() {
        assertThat(validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis())).isNull();
    }

    // --- T-4: GTD expiry ---

    // AC-PT-19
    @Test
    @DisplayName("should reject when gtd expire at is in past")
    void shouldRejectWhenGtdExpireAtIsInPast() {
        long pastExpiry = System.currentTimeMillis() - 60_000L;
        String result = validatorWithStaleness.validate(
                gtdCtx(pastExpiry), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("past");
    }

    // AC-PT-20
    @Test
    @DisplayName("should accept when gtd expire at is in future")
    void shouldAcceptWhenGtdExpireAtIsInFuture() {
        long futureExpiry = System.currentTimeMillis() + 86_400_000L;
        String result = validatorWithStaleness.validate(
                gtdCtx(futureExpiry), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }

    // --- T-4: max-gtd-days (T-0236) ---

    private String validateGtdAt(final Instant expiry) {
        validatorNoStaleness.setVenueClock(VenueClock.of(Clock.fixed(NOW, ZoneOffset.UTC)));
        return validatorNoStaleness.validate(
                gtdCtx(expiry.toEpochMilli()), 1, null, "D", 0, "SENDER", 0, NOW.toEpochMilli());
    }

    @Test
    @DisplayName("should accept gtd order when expiry is the end of the last allowed day")
    void shouldAcceptGtdOrderWhenExpiryIsTheEndOfTheLastAllowedDay() {
        validatorNoStaleness.setMaxGtdDays(30, NEW_YORK);
        // The end of 2026-02-04 in New York: 30 calendar days after 2026-01-05.
        assertThat(validateGtdAt(Instant.parse("2026-02-05T05:00:00Z"))).isNull();
    }

    @Test
    @DisplayName("should reject gtd order when expiry is past the last allowed day")
    void shouldRejectGtdOrderWhenExpiryIsPastTheLastAllowedDay() {
        validatorNoStaleness.setMaxGtdDays(30, NEW_YORK);
        assertThat(validateGtdAt(Instant.parse("2026-02-05T05:00:00.001Z")))
                .isEqualTo("GTD expiry exceeds max-gtd-days limit");
    }

    @Test
    @DisplayName("should count calendar days in the venue zone not in utc")
    void shouldCountCalendarDaysInTheVenueZoneNotInUtc() {
        validatorNoStaleness.setMaxGtdDays(1, NEW_YORK);
        // 03:00 UTC on 2026-01-07 is still 2026-01-06 in New York: one day ahead.
        assertThat(validateGtdAt(Instant.parse("2026-01-07T03:00:00Z"))).isNull();
        // 06:00 UTC on 2026-01-07 is 2026-01-07 in New York: two days ahead.
        assertThat(validateGtdAt(Instant.parse("2026-01-07T06:00:00Z"))).contains("max-gtd-days");
    }

    @Test
    @DisplayName("should not limit gtd expiry when max gtd days is not set")
    void shouldNotLimitGtdExpiryWhenMaxGtdDaysIsNotSet() {
        assertThat(validateGtdAt(Instant.parse("2036-01-01T00:00:00Z"))).isNull();
        validatorNoStaleness.setMaxGtdDays(0, NEW_YORK);
        assertThat(validateGtdAt(Instant.parse("2036-01-01T00:00:00Z"))).isNull();
    }

    @Test
    @DisplayName("should follow the venue clock when the day changes")
    void shouldFollowTheVenueClockWhenTheDayChanges() {
        validatorNoStaleness.setMaxGtdDays(1, NEW_YORK);
        Instant expiry = Instant.parse("2026-01-07T06:00:00Z");
        assertThat(validateGtdAt(expiry)).contains("max-gtd-days");

        // A day later the same expiry is one day ahead.
        Instant nextDay = NOW.plusSeconds(86_400);
        validatorNoStaleness.setVenueClock(VenueClock.of(Clock.fixed(nextDay, ZoneOffset.UTC)));
        assertThat(validatorNoStaleness.validate(
                gtdCtx(expiry.toEpochMilli()), 1, null, "D", 0, "SENDER", 0, nextDay.toEpochMilli())).isNull();
    }

    @Test
    @DisplayName("should skip gtd check when tif is not gtd")
    void shouldSkipGtdCheckWhenTifIsNotGtd() {
        assertThat(validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis())).isNull();
    }
}
