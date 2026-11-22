/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MutablePriceReferenceTest {

    @Test
    @DisplayName("should initialize all fields to zero")
    void shouldInitializeAllFieldsToZero() {
        MutablePriceReference pr = new MutablePriceReference();
        assertThat(pr.eventType()).isEqualTo(0);
        assertThat(pr.instrumentId()).isEqualTo(0);
        assertThat(pr.bestBidPrice()).isEqualTo(0L);
        assertThat(pr.bestAskPrice()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should set and get all fields")
    void shouldSetAndGetAllFields() {
        MutablePriceReference pr = new MutablePriceReference()
                .eventType(3)
                .instrumentId(5)
                .bestBidPrice(10000L)
                .bestAskPrice(10100L);

        assertThat(pr.eventType()).isEqualTo(3);
        assertThat(pr.instrumentId()).isEqualTo(5);
        assertThat(pr.bestBidPrice()).isEqualTo(10000L);
        assertThat(pr.bestAskPrice()).isEqualTo(10100L);
    }

    @Test
    @DisplayName("should reset all fields to zero")
    void shouldResetAllFieldsToZero() {
        MutablePriceReference pr = new MutablePriceReference()
                .eventType(3)
                .instrumentId(5)
                .bestBidPrice(10000L)
                .bestAskPrice(10100L);

        pr.reset();

        assertThat(pr.eventType()).isEqualTo(0);
        assertThat(pr.instrumentId()).isEqualTo(0);
        assertThat(pr.bestBidPrice()).isEqualTo(0L);
        assertThat(pr.bestAskPrice()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should support fluent chaining")
    void shouldSupportFluentChaining() {
        MutablePriceReference pr = new MutablePriceReference()
                .eventType(1)
                .instrumentId(2)
                .bestBidPrice(3L)
                .bestAskPrice(4L);

        // Verify chaining returned the same instance
        assertThat(pr.eventType()).isEqualTo(1);
        assertThat(pr.bestAskPrice()).isEqualTo(4L);
    }
}
