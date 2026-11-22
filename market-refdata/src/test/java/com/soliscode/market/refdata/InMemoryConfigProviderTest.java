/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `InMemoryConfigProvider`.
@Tag("unit")
class InMemoryConfigProviderTest {

    @Test
    @DisplayName("should return default when key not set")
    void shouldReturnDefaultWhenKeyNotSet() {
        InMemoryConfigProvider provider = new InMemoryConfigProvider();
        assertThat(provider.getLong("missing.key", -1L)).isEqualTo(-1L);
        assertThat(provider.getLong("missing.key", 42L)).isEqualTo(42L);
    }

    @Test
    @DisplayName("should return set value")
    void shouldReturnSetValue() {
        InMemoryConfigProvider provider = new InMemoryConfigProvider();
        provider.set("risk.max-order-notional", 5_000_000L);
        assertThat(provider.getLong("risk.max-order-notional", -1L))
                .isEqualTo(5_000_000L);
    }

    @Test
    @DisplayName("should overwrite previous value")
    void shouldOverwritePreviousValue() {
        InMemoryConfigProvider provider = new InMemoryConfigProvider();
        provider.set("key", 100L);
        provider.set("key", 200L);
        assertThat(provider.getLong("key", -1L)).isEqualTo(200L);
    }

    @Test
    @DisplayName("should notify listener when value changes")
    void shouldNotifyListenerWhenValueChanges() {
        InMemoryConfigProvider provider = new InMemoryConfigProvider();
        AtomicReference<String> capturedKey = new AtomicReference<>();
        AtomicLong capturedOld = new AtomicLong();
        AtomicLong capturedNew = new AtomicLong();

        provider.addListener("key", (key, oldValue, newValue) -> {
            capturedKey.set(key);
            capturedOld.set(oldValue);
            capturedNew.set(newValue);
        });

        provider.set("key", 42L);
        assertThat(capturedKey.get()).isEqualTo("key");
        assertThat(capturedOld.get()).isEqualTo(-1L);
        assertThat(capturedNew.get()).isEqualTo(42L);
    }

    @Test
    @DisplayName("should notify listener on subsequent change")
    void shouldNotifyListenerOnSubsequentChange() {
        InMemoryConfigProvider provider = new InMemoryConfigProvider();
        AtomicLong capturedOld = new AtomicLong();
        AtomicLong capturedNew = new AtomicLong();

        provider.set("key", 10L);
        provider.addListener("key", (key, oldValue, newValue) -> {
            capturedOld.set(oldValue);
            capturedNew.set(newValue);
        });

        provider.set("key", 20L);
        assertThat(capturedOld.get()).isEqualTo(10L);
        assertThat(capturedNew.get()).isEqualTo(20L);
    }

    @Test
    @DisplayName("should not notify listener when value unchanged")
    void shouldNotNotifyListenerWhenValueUnchanged() {
        InMemoryConfigProvider provider = new InMemoryConfigProvider();
        provider.set("key", 100L);

        AtomicLong callCount = new AtomicLong(0);
        provider.addListener("key", (key, oldValue, newValue) -> callCount.incrementAndGet());

        provider.set("key", 100L);
        assertThat(callCount.get()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should not notify listener for different key")
    void shouldNotNotifyListenerForDifferentKey() {
        InMemoryConfigProvider provider = new InMemoryConfigProvider();
        AtomicLong callCount = new AtomicLong(0);
        provider.addListener("key-a", (key, oldValue, newValue) -> callCount.incrementAndGet());

        provider.set("key-b", 99L);
        assertThat(callCount.get()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should support multiple listeners for same key")
    void shouldSupportMultipleListenersForSameKey() {
        InMemoryConfigProvider provider = new InMemoryConfigProvider();
        AtomicLong count1 = new AtomicLong(0);
        AtomicLong count2 = new AtomicLong(0);

        provider.addListener("key", (k, o, n) -> count1.incrementAndGet());
        provider.addListener("key", (k, o, n) -> count2.incrementAndGet());

        provider.set("key", 1L);
        assertThat(count1.get()).isEqualTo(1L);
        assertThat(count2.get()).isEqualTo(1L);
    }
}
