package com.soliscode.market.session;

import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-PT-15 through AC-PT-20, AC-PT-46, AC-PT-47: time rules T-1 through T-4.
@Tag("unit")
class PreTradeValidatorTimeTest {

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
    void should_reject_when_transactTimeIsTooStale() {
        long staleTime = System.currentTimeMillis() - 10_000L;
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, staleTime);
        assertThat(result).contains("too old");
    }

    // AC-PT-16: T-1 within threshold
    @Test
    void should_accept_when_transactTimeIsWithinStalenessThreshold() {
        long recentTime = System.currentTimeMillis() - 1_000L;
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, recentTime);
        assertThat(result).isNull();
    }

    // AC-PT-46: T-2 future skew
    @Test
    void should_reject_when_transactTimeIsTooFarInFuture() {
        long futureTime = System.currentTimeMillis() + 10_000L;
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, futureTime);
        assertThat(result).contains("future");
    }

    // AC-PT-47: slight future within tolerance
    @Test
    void should_accept_when_transactTimeIsSlightlyInFuture() {
        long slightFuture = System.currentTimeMillis() + 1_000L;
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, slightFuture);
        assertThat(result).isNull();
    }

    // TransactTime not configured
    @Test
    void should_skipTransactTimeCheck_when_notConfigured() {
        long staleTime = System.currentTimeMillis() - 100_000L;
        String result = validatorNoStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, staleTime);
        assertThat(result).isNull();
    }

    // --- T-3: Trading hours ---

    // AC-PT-17
    @Test
    void should_reject_when_outsideTradingHours() {
        marketStateManager.close();
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("not open");
    }

    // AC-PT-18
    @Test
    void should_acceptCancel_when_outsideTradingHours() {
        marketStateManager.close();
        String result = validatorWithStaleness.validate(
                ctx(), 1, null, "F", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }

    @Test
    void should_acceptNewOrder_when_withinTradingHours() {
        assertThat(validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis())).isNull();
    }

    // --- T-4: GTD expiry ---

    // AC-PT-19
    @Test
    void should_reject_when_gtdExpireAtIsInPast() {
        long pastExpiry = System.currentTimeMillis() - 60_000L;
        String result = validatorWithStaleness.validate(
                gtdCtx(pastExpiry), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("past");
    }

    // AC-PT-20
    @Test
    void should_accept_when_gtdExpireAtIsInFuture() {
        long futureExpiry = System.currentTimeMillis() + 86_400_000L;
        String result = validatorWithStaleness.validate(
                gtdCtx(futureExpiry), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).isNull();
    }

    @Test
    void should_skip_gtdCheck_when_tifIsNotGtd() {
        assertThat(validatorWithStaleness.validate(
                ctx(), 1, null, "D", 0, "SENDER", 0, System.currentTimeMillis())).isNull();
    }
}
