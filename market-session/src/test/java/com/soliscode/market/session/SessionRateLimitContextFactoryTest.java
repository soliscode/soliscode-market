package com.soliscode.market.session;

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
    void create_returnsContext_withoutFirm() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 0.0, 0.0), 60, false,
                registry, false, false);

        SessionRateLimitContext ctx = factory.create(1, 0);

        assertThat(ctx).isNotNull();
    }

    @Test
    void create_returnsDifferentContexts_perSession() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 0.0, 0.0), 60, false,
                registry, false, false);

        SessionRateLimitContext ctx1 = factory.create(1, 0);
        SessionRateLimitContext ctx2 = factory.create(2, 0);

        assertThat(ctx1).isNotSameAs(ctx2);
    }

    @Test
    void create_withOtrEnabled_createsOtrMonitor() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 0.0, 0.0), 60, true,
                registry, false, false);

        SessionRateLimitContext ctx = factory.create(1, 5);

        assertThat(ctx).isNotNull();
        // otrEnabled=true means an OrderToTradeMonitor is created
    }

    @Test
    void create_withFirmEnabled_butNotLazy_doesNotCreateBucket() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 500.0, 50.0), 60, false,
                registry, true, false);

        factory.create(1, 10);

        // allowLazyFirmBuckets=false → factory does not create a bucket for unknown firm
        assertThat(registry.bucketFor(10)).isNull();
    }

    @Test
    void create_withLazyFirmBuckets_createsBucketOnDemand() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 500.0, 50.0), 60, false,
                registry, true, true);

        assertThat(registry.bucketFor(99)).isNull();

        factory.create(1, 99); // firmId=99 not pre-registered

        assertThat(registry.bucketFor(99)).isNotNull();
    }

    @Test
    void create_withFirmEnabled_butNoFirmId_skipsRegistration() {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(
                settings(100.0, 10.0, 500.0, 50.0), 60, false,
                registry, true, true);

        factory.create(1, 0); // firmId=0 → skip

        assertThat(registry.bucketFor(0)).isNull();
    }

    @Test
    void create_withExistingFirmBucket_doesNotReplaceIt() {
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
    void create_sessionBucket_readsLiveCaps() {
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
