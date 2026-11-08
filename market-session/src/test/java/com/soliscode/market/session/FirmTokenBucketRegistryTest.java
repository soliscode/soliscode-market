package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("should return null for unregistered firm")
    void shouldReturnNullForUnregisteredFirm() {
        assertThat(registry.bucketFor(999)).isNull();
    }

    @Test
    @DisplayName("should return bucket after register")
    void shouldReturnBucketAfterRegister() {
        FirmTokenBucket bucket = new FirmTokenBucket(100.0, 10.0);
        registry.register(1, bucket);
        assertThat(registry.bucketFor(1)).isSameAs(bucket);
    }

    @Test
    @DisplayName("should isolate per firm")
    void shouldIsolatePerFirm() {
        FirmTokenBucket bucket1 = new FirmTokenBucket(100.0, 10.0);
        FirmTokenBucket bucket2 = new FirmTokenBucket(200.0, 20.0);
        registry.register(1, bucket1);
        registry.register(2, bucket2);
        assertThat(registry.bucketFor(1)).isSameAs(bucket1);
        assertThat(registry.bucketFor(2)).isSameAs(bucket2);
    }

    @Test
    @DisplayName("should overwrite on re register")
    void shouldOverwriteOnReRegister() {
        FirmTokenBucket bucket1 = new FirmTokenBucket(100.0, 10.0);
        FirmTokenBucket bucket2 = new FirmTokenBucket(200.0, 20.0);
        registry.register(1, bucket1);
        registry.register(1, bucket2);
        assertThat(registry.bucketFor(1)).isSameAs(bucket2);
    }
}
