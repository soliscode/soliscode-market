/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class MutableBookChangedTest {

    @Test
    @DisplayName("should initialize with zero level counts")
    void shouldInitializeWithZeroLevelCounts() {
        MutableBookChanged bc = new MutableBookChanged(5);
        assertThat(bc.bidLevelCount()).isEqualTo(0);
        assertThat(bc.askLevelCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("should set and get bid level")
    void shouldSetAndGetBidLevel() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.bidLevelCount(1);
        bc.setBidLevel(0, 10000L, 100L);

        assertThat(bc.bidPrice(0)).isEqualTo(10000L);
        assertThat(bc.bidQuantity(0)).isEqualTo(100L);
    }

    @Test
    @DisplayName("should set and get ask level")
    void shouldSetAndGetAskLevel() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.askLevelCount(1);
        bc.setAskLevel(0, 10100L, 200L);

        assertThat(bc.askPrice(0)).isEqualTo(10100L);
        assertThat(bc.askQuantity(0)).isEqualTo(200L);
    }

    @Test
    @DisplayName("should support multiple levels")
    void shouldSupportMultipleLevels() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.bidLevelCount(3);
        bc.setBidLevel(0, 10000L, 100L);
        bc.setBidLevel(1, 9900L, 200L);
        bc.setBidLevel(2, 9800L, 300L);

        assertThat(bc.bidPrice(2)).isEqualTo(9800L);
        assertThat(bc.bidQuantity(2)).isEqualTo(300L);
    }

    @Test
    @DisplayName("should reset level counts to zero")
    void shouldResetLevelCountsToZero() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.bidLevelCount(3);
        bc.askLevelCount(2);
        bc.reset();

        assertThat(bc.bidLevelCount()).isEqualTo(0);
        assertThat(bc.askLevelCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("should set and get instrument id")
    void shouldSetAndGetInstrumentId() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.instrumentId(42);
        assertThat(bc.instrumentId()).isEqualTo(42);
    }

    @Test
    @DisplayName("should report max depth")
    void shouldReportMaxDepth() {
        MutableBookChanged bc = new MutableBookChanged(10);
        assertThat(bc.maxDepth()).isEqualTo(10);
    }

    @Test
    @DisplayName("should reject non positive max depth")
    void shouldRejectNonPositiveMaxDepth() {
        assertThatThrownBy(() -> new MutableBookChanged(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MutableBookChanged(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("should throw exception when level index out of bounds")
    void shouldThrowExceptionWhenLevelIndexOutOfBounds() {
        MutableBookChanged bc = new MutableBookChanged(3);
        assertThatThrownBy(() -> bc.setBidLevel(3, 10000L, 100L))
                .isInstanceOf(ArrayIndexOutOfBoundsException.class);
        assertThatThrownBy(() -> bc.setAskLevel(3, 10000L, 100L))
                .isInstanceOf(ArrayIndexOutOfBoundsException.class);
    }

    @Test
    @DisplayName("should preserve arrays after reset when reset called")
    void shouldPreserveArraysAfterResetWhenResetCalled() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.bidLevelCount(2);
        bc.setBidLevel(0, 10000L, 100L);
        bc.setBidLevel(1, 9900L, 200L);
        bc.reset();

        // Arrays retain old values after reset (caller must not rely on reset clearing arrays)
        assertThat(bc.bidPrice(0)).isEqualTo(10000L);
        assertThat(bc.bidPrice(1)).isEqualTo(9900L);
    }
}
