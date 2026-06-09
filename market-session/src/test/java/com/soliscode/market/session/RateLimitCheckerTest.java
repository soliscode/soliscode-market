package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RL-01 through AC-RL-29: rate limit checker orchestration.
@Tag("unit")
class RateLimitCheckerTest {

    private FirmTokenBucketRegistry firmBucketRegistry;

    @BeforeEach
    void setUp() {
        firmBucketRegistry = new FirmTokenBucketRegistry();
    }

    private RateLimitChecker checker(final boolean firmEnabled, final @Nullable Double warningPct,
                                     final @Nullable Double otrMax, final RateLimitChecker.@Nullable OtrAction action) {
        double otr = otrMax != null ? otrMax : Double.MAX_VALUE;
        RateLimitChecker.OtrAction act =
                action != null ? action : RateLimitChecker.OtrAction.MONITOR;
        double warn = warningPct != null ? warningPct : 0.0;
        RateLimitSettings settings = new RateLimitSettings(0.0, 0.0, 0.0, 0.0, otr, act, warn);
        return new RateLimitChecker(
                MessageWeightTable.allOnes(), firmBucketRegistry, firmEnabled, settings);
    }

    private static RateLimitSettings noOtrSettings() {
        return new RateLimitSettings(
                0.0, 0.0, 0.0, 0.0, Double.MAX_VALUE, RateLimitChecker.OtrAction.MONITOR, 0.0);
    }

    // --- AC-RL-01: session bucket pass ---
    @Test
    void should_passCheck_whenSessionBucketHasSufficientTokens() {
        RateLimitChecker checker = checker(false, null, null, null);
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(bucket, null);
        assertThat(checker.check("D", ctx, 0)).isNull();
    }

    // --- AC-RL-02: session bucket reject ---
    @Test
    void should_rejectWithSessionText_whenSessionBucketExhausted() {
        RateLimitChecker checker = checker(false, null, null, null);
        WeightedTokenBucket bucket = new WeightedTokenBucket(1.0, 0.0);
        // exhaust
        bucket.tryConsume(1.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(bucket, null);
        String result = checker.check("D", ctx, 0);
        assertThat(result).contains("session message rate");
    }

    // --- AC-RL-10: firm bucket pass ---
    @Test
    void should_passCheck_whenFirmBucketEnabled_and_bothHaveTokens() {
        FirmTokenBucket firmBucket = new FirmTokenBucket(100.0, 0.0);
        firmBucketRegistry.register(1, firmBucket);
        RateLimitChecker checker = checker(true, null, null, null);
        WeightedTokenBucket sessionBucket = new WeightedTokenBucket(100.0, 0.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(sessionBucket, null);
        assertThat(checker.check("D", ctx, 1)).isNull();
    }

    // --- AC-RL-11: firm bucket reject ---
    @Test
    void should_rejectWithFirmText_whenFirmBucketExhausted() {
        FirmTokenBucket firmBucket = new FirmTokenBucket(1.0, 0.0);
        // exhaust
        firmBucket.tryConsume(1.0);
        firmBucketRegistry.register(1, firmBucket);
        RateLimitChecker checker = checker(true, null, null, null);
        WeightedTokenBucket sessionBucket = new WeightedTokenBucket(100.0, 0.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(sessionBucket, null);
        String result = checker.check("D", ctx, 1);
        assertThat(result).contains("firm message rate");
    }

    // --- AC-RL-12: refund session on firm rejection ---
    @Test
    void should_refundSessionTokens_whenFirmBucketRejects() {
        FirmTokenBucket firmBucket = new FirmTokenBucket(1.0, 0.0);
        // exhaust firm
        firmBucket.tryConsume(1.0);
        firmBucketRegistry.register(1, firmBucket);
        RateLimitChecker checker = checker(true, null, null, null);
        WeightedTokenBucket sessionBucket = new WeightedTokenBucket(2.0, 0.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(sessionBucket, null);

        // First check: firm rejects, session should be refunded
        checker.check("D", ctx, 1);
        // Session bucket should still have 2 tokens (1 consumed then refunded)
        assertThat(sessionBucket.tryConsume(2.0)).isTrue();
    }

    // --- Rate limiting disabled ---
    @Test
    void should_returnNull_whenRateLimitingDisabled() {
        RateLimitChecker checker = checker(false, null, null, null);
        assertThat(checker.check("D", null, 0)).isNull();
    }

    // --- OTR REJECT mode ---
    @Test
    void should_rejectInOtrRejectMode_whenRatioExceeded() {
        RateLimitChecker checker = checker(false, null, 5.0, RateLimitChecker.OtrAction.REJECT);
        OrderToTradeMonitor otr = new OrderToTradeMonitor(300);
        for (int i = 0; i < 10; i++) {
            otr.recordOrder();
        }
        // ratio = POSITIVE_INFINITY (no trades) > 5.0
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(bucket, otr);
        String result = checker.check("D", ctx, 0);
        assertThat(result).contains("order-to-trade ratio");
    }

    // --- OTR MONITOR mode ---
    @Test
    void should_returnNull_inOtrMonitorMode_whenRatioExceeded() {
        RateLimitChecker checker = checker(false, null, 5.0, RateLimitChecker.OtrAction.MONITOR);
        OrderToTradeMonitor otr = new OrderToTradeMonitor(300);
        for (int i = 0; i < 10; i++) {
            otr.recordOrder();
        }
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(bucket, otr);
        // MONITOR mode: no rejection
        assertThat(checker.check("D", ctx, 0)).isNull();
    }

    // --- Zero-weight messages are effectively exempt ---
    @Test
    void should_notConsumeTokens_whenWeightIsZero() {
        MessageWeightTable table = MessageWeightTable.of(1.0, 0.0, 1.0, 1.0, 1.0, 1.0, 1.0);
        RateLimitChecker checker = new RateLimitChecker(
                table, firmBucketRegistry, false, noOtrSettings());
        WeightedTokenBucket bucket = new WeightedTokenBucket(1.0, 0.0);
        // exhaust
        bucket.tryConsume(1.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(bucket, null);
        // Cancel (F) has weight 0; should pass even with exhausted bucket
        // (tryConsume(0.0) succeeds because 0 >= 0)
        assertThat(checker.check("F", ctx, 0)).isNull();
    }

    // --- Weighted token consumption ---
    @Test
    void should_consumeWeightedTokens_perMessageType() {
        MessageWeightTable table = MessageWeightTable.of(2.0, 0.5, 1.0, 1.0, 1.0, 1.0, 1.0);
        RateLimitChecker checker = new RateLimitChecker(
                table, firmBucketRegistry, false, noOtrSettings());
        WeightedTokenBucket bucket = new WeightedTokenBucket(3.0, 0.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(bucket, null);
        // NOS consumes 2.0 tokens
        assertThat(checker.check("D", ctx, 0)).isNull();
        // Only 1.0 left, next NOS (2.0) should fail
        assertThat(checker.check("D", ctx, 0)).isNotNull();
    }

    // --- Firm bucket not checked when no firm ---
    @Test
    void should_handleNullFirmId_whenFirmBucketNotApplicable() {
        RateLimitChecker checker = checker(true, null, null, null);
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(bucket, null);
        // firmId=0 means no firm
        assertThat(checker.check("D", ctx, 0)).isNull();
    }

    // --- Both buckets disabled ---
    @Test
    void should_returnNull_whenBothBucketsDisabled() {
        RateLimitChecker checker = checker(false, null, null, null);
        SessionRateLimitContext ctx = new SessionRateLimitContext(null, null);
        assertThat(checker.check("D", ctx, 0)).isNull();
    }

    // --- Session rejects before firm ---
    @Test
    void should_notRefundSession_whenSessionBucketRejects() {
        FirmTokenBucket firmBucket = new FirmTokenBucket(100.0, 0.0);
        firmBucketRegistry.register(1, firmBucket);
        RateLimitChecker checker = checker(true, null, null, null);
        WeightedTokenBucket sessionBucket = new WeightedTokenBucket(1.0, 0.0);
        // exhaust
        sessionBucket.tryConsume(1.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(sessionBucket, null);
        String result = checker.check("D", ctx, 1);
        assertThat(result).contains("session");
        // Firm bucket should NOT have been consumed
        assertThat(firmBucket.tryConsume(100.0)).isTrue();
    }

    // --- Firm bucket not checked when firmId unknown ---
    @Test
    void should_checkFirmBucketOnly_whenFirmIdPresent() {
        RateLimitChecker checker = checker(true, null, null, null);
        WeightedTokenBucket bucket = new WeightedTokenBucket(100.0, 0.0);
        SessionRateLimitContext ctx = new SessionRateLimitContext(bucket, null);
        // firmId=0 => firm bucket not checked
        assertThat(checker.check("D", ctx, 0)).isNull();
    }
}
