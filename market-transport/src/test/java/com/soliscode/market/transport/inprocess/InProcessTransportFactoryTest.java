/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class InProcessTransportFactoryTest {

    @Test
    @DisplayName("should create mpsc transport when create mpsc called")
    void shouldCreateMpscTransportWhenCreateMpscCalled() {
        InProcessTransportFactory factory = new InProcessTransportFactory(64);
        InProcessTransport<?, ?> t = factory.createMpsc();
        assertThat(t).isNotNull();
        t.close();
    }

    @Test
    @DisplayName("should create spsc transport when create spsc called")
    void shouldCreateSpscTransportWhenCreateSpscCalled() {
        InProcessTransportFactory factory = new InProcessTransportFactory(64);
        InProcessTransport<?, ?> t = factory.createSpsc();
        assertThat(t).isNotNull();
        t.close();
    }

    @Test
    @DisplayName("should throw exception when capacity not power of two")
    void shouldThrowExceptionWhenCapacityNotPowerOfTwo() {
        assertThatThrownBy(() -> new InProcessTransportFactory(100))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("should accept all power of two capacities")
    void shouldAcceptAllPowerOfTwoCapacities() {
        for (int cap = 1; cap <= 65536; cap *= 2) {
            final int c = cap;
            assertThatNoException().isThrownBy(() -> {
                InProcessTransportFactory f = new InProcessTransportFactory(c);
                assertThat(f.queueCapacity()).isEqualTo(c);
            });
        }
    }

    @Test
    @DisplayName("should use configured capacity when creating")
    void shouldUseConfiguredCapacityWhenCreating() {
        InProcessTransportFactory factory = new InProcessTransportFactory(4);
        InProcessTransport<MutableMatchingCommand, MutableMatchingEvent> t = factory.createSpsc();
        try {
            MutableMatchingCommand cmd = new MutableMatchingCommand().commandType(1).orderId(1L);
            // Fill 4 slots
            for (int i = 0; i < 4; i++) {
                assertThat(t.send(new MutableMatchingCommand().commandType(1).orderId(i))).isTrue();
            }
            // 5th should fail
            assertThat(t.send(cmd)).isFalse();
        } finally {
            t.close();
        }
    }
}
