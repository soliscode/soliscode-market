package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SessionRateLimitContextFactoryTest {

    private static RateLimitSettings settings(final double sessionCap, final double sessionRefill,
                                              final double firmCap, final double firmRefill) {
        return new RateLimitSettings(sessionCap, sessionRefill, firmCap, firmRefill,
                Double.MAX_VALUE, RateLimitChecker.OtrAction.MONITOR, 0.0);
    }

    @Test
    @DisplayName("create returns context without firm")
    void createReturnsContextWithoutFirm() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 0.0, 0.0), 60, false,
                registry, false, false);

        SessionRateLimitContext ctx = factory.create(1, 0);

        assertThat(ctx).isNotNull();
    }

    @Test
    @DisplayName("create returns different contexts per session")
    void createReturnsDifferentContextsPerSession() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 0.0, 0.0), 60, false,
                registry, false, false);

        SessionRateLimitContext ctx1 = factory.create(1, 0);
        SessionRateLimitContext ctx2 = factory.create(2, 0);

        assertThat(ctx1).isNotSameAs(ctx2);
    }

    @Test
    @DisplayName("create with otr enabled creates otr monitor")
    void createWithOtrEnabledCreatesOtrMonitor() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 0.0, 0.0), 60, true,
                registry, false, false);

        SessionRateLimitContext ctx = factory.create(1, 5);

        assertThat(ctx).isNotNull();
        // otrEnabled=true means an OrderToTradeMonitor is created
    }

    @Test
    @DisplayName("create with firm enabled but not lazy does not create bucket")
    void createWithFirmEnabledButNotLazyDoesNotCreateBucket() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 500.0, 50.0), 60, false,
                registry, true, false);

        factory.create(1, 10);

        // allowLazyFirmBuckets=false → factory does not create a bucket for unknown firm
        assertThat(registry.bucketFor(10)).isNull();
    }

    @Test
    @DisplayName("create with lazy firm buckets creates bucket on demand")
    void createWithLazyFirmBucketsCreatesBucketOnDemand() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 500.0, 50.0), 60, false,
                registry, true, true);

        assertThat(registry.bucketFor(99)).isNull();

        factory.create(1, 99); // firmId=99 not pre-registered

        assertThat(registry.bucketFor(99)).isNotNull();
    }

    @Test
    @DisplayName("create with firm enabled but no firm id skips registration")
    void createWithFirmEnabledButNoFirmIdSkipsRegistration() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 500.0, 50.0), 60, false,
                registry, true, true);

        factory.create(1, 0); // firmId=0 → skip

        assertThat(registry.bucketFor(0)).isNull();
    }

    @Test
    @DisplayName("create with existing firm bucket does not replace it")
    void createWithExistingFirmBucketDoesNotReplaceIt() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        FirmTokenBucket existingBucket = new FirmTokenBucket(999.0, 99.0);
        registry.register(7, existingBucket);

        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 500.0, 50.0), 60, false,
                registry, true, true);

        factory.create(1, 7);

        assertThat(registry.bucketFor(7)).isSameAs(existingBucket);
    }

    @Test
    @DisplayName("create session bucket reads live caps")
    void createSessionBucketReadsLiveCaps() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        RateLimitSettings settings = settings(2.0, 0.0, 0.0, 0.0);
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings, 60, false, registry, false, false);

        WeightedTokenBucket bucket = factory.create(1, 0).tokenBucket();
        assertThat(bucket).isNotNull();
        // capacity=2, refill=0 → two consumes pass, third fails
        assertThat(bucket.tryConsume(1.0)).isTrue();
        assertThat(bucket.tryConsume(1.0)).isTrue();
        assertThat(bucket.tryConsume(1.0)).isFalse();

        // Raise the cap at runtime → generation bumps → bucket refills to
        // the new capacity on next access.
        settings.setSessionCapacity(5.0);
        assertThat(bucket.tryConsume(5.0)).isTrue();
        assertThat(bucket.tryConsume(1.0)).isFalse();
    }
}
