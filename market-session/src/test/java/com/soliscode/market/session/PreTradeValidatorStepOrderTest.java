package com.soliscode.market.session;

import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// Validation step ordering: first failure stops; correct precedence.
@Tag("unit")
class PreTradeValidatorStepOrderTest {

    private static final int FIRM_ID = 1;

    private KillSwitchRegistry killSwitchRegistry;
    private SessionTradingStateCache tradingStateCache;
    private InMemoryMembershipService membershipService;
    private MarketStateManager marketStateManager;
    private PreTradeValidator validator;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);

        killSwitchRegistry = new KillSwitchRegistry();
        tradingStateCache = new SessionTradingStateCache();
        membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(
                new Firm(FIRM_ID, "firm1", false, false, 0L, 0L),
                Principal.SYSTEM);
        marketStateManager = new MarketStateManager();
        marketStateManager.open();
        tradingStateCache.setState(1, TradingState.CONTINUOUS);

        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", FIRM_ID, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));

        validator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                marketStateManager, tradingStateCache, sessionRegistry,
                killSwitchRegistry, membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(),
                        new FirmTokenBucketRegistry(), false, null, null, null),
                60_000L, 5_000L, 10_000);
    }

    private void suspendFirm() {
        membershipService.applyFirmSuspended(
                new Firm(FIRM_ID, "firm1", false, true, 0L, 1L),
                Principal.SYSTEM, "test suspension");
    }

    private OrderContext ctx() {
        return new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                0, 0, 0, 10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private @Nullable String validate(final String msgType) {
        return validator.validate(ctx(), 1, null, msgType, FIRM_ID, "SENDER", 0,
                System.currentTimeMillis());
    }

    @Test
    @DisplayName("should pass all steps when all conditions met")
    void shouldPassAllStepsWhenAllConditionsMet() {
        assertThat(validate("D")).isNull();
    }

    @Test
    @DisplayName("should evaluate step 0 before step 3 when kill switch active")
    void shouldEvaluateStep0BeforeStep3WhenKillSwitchActive() {
        killSwitchRegistry.blockSession(1);
        tradingStateCache.setState(1, TradingState.HALTED);
        String result = validate("D");
        assertThat(result).contains("Kill switch");
    }

    @Test
    @DisplayName("should stop at step 3 not reach step 4 when instrument halted")
    void shouldStopAtStep3NotReachStep4WhenInstrumentHalted() {
        tradingStateCache.setState(1, TradingState.HALTED);
        suspendFirm();
        String result = validate("D");
        assertThat(result).contains("HALTED");
    }

    @Test
    @DisplayName("should exempt cancel from all steps")
    void shouldExemptCancelFromAllSteps() {
        killSwitchRegistry.blockSession(1);
        tradingStateCache.setState(1, TradingState.HALTED);
        suspendFirm();
        marketStateManager.close();
        assertThat(validate("F")).isNull();
    }

    @Test
    @DisplayName("should return null for cancel request when all checks would fail")
    void shouldReturnNullForCancelRequestWhenAllChecksWouldFail() {
        killSwitchRegistry.blockSession(1);
        tradingStateCache.setState(1, TradingState.HALTED);
        suspendFirm();
        marketStateManager.close();
        assertThat(validate("F")).isNull();
    }

    @Test
    @DisplayName("should evaluate instrument state before firm suspension")
    void shouldEvaluateInstrumentStateBeforeFirmSuspension() {
        tradingStateCache.setState(1, TradingState.HALTED);
        suspendFirm();
        String result = validate("D");
        assertThat(result).contains("HALTED");
    }

    @Test
    @DisplayName("should evaluate suspension before trading hours")
    void shouldEvaluateSuspensionBeforeTradingHours() {
        suspendFirm();
        marketStateManager.close();
        String result = validate("D");
        assertThat(result).contains("suspended");
    }

    @Test
    @DisplayName("should evaluate rate limit before price checks")
    void shouldEvaluateRateLimitBeforePriceChecks() {
        WeightedTokenBucket bucket = new WeightedTokenBucket(1.0, 0.0);
        bucket.tryConsume(1.0);
        SessionRateLimitContext rlCtx = new SessionRateLimitContext(bucket, null);
        String result = validator.validate(
                new OrderContext((1L << 48) | 1L, "ORD-001", 1, 1,
                        0, 0, 0, -1L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0),
                1, rlCtx, "D", FIRM_ID, "SENDER", 0, System.currentTimeMillis());
        assertThat(result).contains("Rate limit");
    }
}
