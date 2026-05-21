package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RL-13, AC-RL-14, AC-RL-26: firm token bucket registry lookup.
@Tag("unit")
class FirmTokenBucketRegistryTest {

    private FirmTokenBucketRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new FirmTokenBucketRegistry();
    }

    @Test
    void should_returnNull_forUnregisteredFirm() {
        assertThat(registry.bucketFor(999)).isNull();
    }

    @Test
    void should_returnBucket_afterRegister() {
        FirmTokenBucket bucket = new FirmTokenBucket(100.0, 10.0);
        registry.register(1, bucket);
        assertThat(registry.bucketFor(1)).isSameAs(bucket);
    }

    @Test
    void should_isolatePerFirm() {
        FirmTokenBucket bucket1 = new FirmTokenBucket(100.0, 10.0);
        FirmTokenBucket bucket2 = new FirmTokenBucket(200.0, 20.0);
        registry.register(1, bucket1);
        registry.register(2, bucket2);
        assertThat(registry.bucketFor(1)).isSameAs(bucket1);
        assertThat(registry.bucketFor(2)).isSameAs(bucket2);
    }

    @Test
    void should_overwriteOnReRegister() {
        FirmTokenBucket bucket1 = new FirmTokenBucket(100.0, 10.0);
        FirmTokenBucket bucket2 = new FirmTokenBucket(200.0, 20.0);
        registry.register(1, bucket1);
        registry.register(1, bucket2);
        assertThat(registry.bucketFor(1)).isSameAs(bucket2);
    }
}
