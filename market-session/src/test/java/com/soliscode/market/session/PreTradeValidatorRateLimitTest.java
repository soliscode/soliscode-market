package com.soliscode.market.session;

import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-PT-48 through AC-PT-52: rate limit integration in PreTradeValidator (step 11).
@Tag("unit")
class PreTradeValidatorRateLimitTest {

    private PreTradeValidator validator;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        MarketStateManager marketStateManager = new MarketStateManager();
        marketStateManager.open();
        SessionTradingStateCache tradingStateCache = new SessionTradingStateCache();
        tradingStateCache.setState(1, TradingState.CONTINUOUS);
        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        validator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                marketStateManager, tradingStateCache, sessionRegistry,
                new KillSwitchRegistry(),
                new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                60_000L, 5_000L, 10_000);
    }

    private OrderContext ctx() {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                0, 0, 0, 10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    // AC-PT-48: within rate limit
    @Test
    @DisplayName("should accept orders within rate limit")
    void shouldAcceptOrdersWithinRateLimit() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        SessionRateLimitContext rlCtx = new SessionRateLimitContext(bucket, null);
        String result = validator.validate(ctx(), 1, rlCtx, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }

    // AC-PT-49: rate limit exceeded
    @Test
    @DisplayName("should reject when rate limit exceeded")
    void shouldRejectWhenRateLimitExceeded() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(1.0, 0.0);
        bucket.tryConsume(1.0);
        SessionRateLimitContext rlCtx = new SessionRateLimitContext(bucket, null);
        String result = validator.validate(ctx(), 1, rlCtx, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("Rate limit");
    }

    // AC-PT-50: cancel does not consume rate limit
    @Test
    @DisplayName("should not consume rate limit token for cancel request")
    void shouldNotConsumeRateLimitTokenForCancelRequest() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(1.0, 0.0);
        bucket.tryConsume(1.0);
        SessionRateLimitContext rlCtx = new SessionRateLimitContext(bucket, null);
        String result = validator.validate(ctx(), 1, rlCtx, "F", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }

    @Test
    @DisplayName("should skip rate limit check when not configured")
    void shouldSkipRateLimitCheckWhenNotConfigured() {
        String result = validator.validate(ctx(), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }

    // AC-PT-51: max resting orders. T-0260: counted by RestingOrderCounts, per session (the
    // validator's restingOrderCount argument is no longer read).
    @Test
    @DisplayName("should reject when max resting orders reached")
    void shouldRejectWhenMaxRestingOrdersReached() {
        RestingOrderCounts counts = new RestingOrderCounts(1, 0, 0);
        counts.tryAdd(99L, 1, 0);
        validator.setRestingOrderCounts(counts);

        String result = validator.validate(ctx(), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());

        assertThat(result).isEqualTo("Maximum resting order count exceeded: session");
    }

    // AC-PT-52: below max resting
    @Test
    @DisplayName("should accept when below max resting orders")
    void shouldAcceptWhenBelowMaxRestingOrders() {
        RestingOrderCounts counts = new RestingOrderCounts(2, 0, 0);
        counts.tryAdd(99L, 1, 0);
        validator.setRestingOrderCounts(counts);

        String result = validator.validate(ctx(), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());

        assertThat(result).isNull();
        assertThat(counts.countOfSession(1)).isEqualTo(2);
    }
}
