/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Wire-byte mapping for `RelayFrameType`.
@Tag("unit")
class RelayFrameTypeTest {

    @Test
    @DisplayName("should map each constant to its wire byte")
    void shouldMapEachConstantToItsWireByte() {
        assertThat(RelayFrameType.DUMP_BEGIN.value()).isEqualTo((byte) 0x02);
        assertThat(RelayFrameType.DUMP_ENTRY.value()).isEqualTo((byte) 0x03);
        assertThat(RelayFrameType.DUMP_END.value()).isEqualTo((byte) 0x04);
        assertThat(RelayFrameType.MATCHING_EVENT.value()).isEqualTo((byte) 0x07);
    }

    @Test
    @DisplayName("should resolve byte back to constant")
    void shouldResolveByteBackToConstant() {
        assertThat(RelayFrameType.fromByte((byte) 0x02)).isEqualTo(RelayFrameType.DUMP_BEGIN);
        assertThat(RelayFrameType.fromByte((byte) 0x07)).isEqualTo(RelayFrameType.MATCHING_EVENT);
    }

    @Test
    @DisplayName("should return null for unknown byte")
    void shouldReturnNullForUnknownByte() {
        assertThat(RelayFrameType.fromByte((byte) 0x00)).isNull();
        assertThat(RelayFrameType.fromByte((byte) 0x01)).isNull(); // legacy SNAPSHOT removed
        assertThat(RelayFrameType.fromByte((byte) 0x05)).isNull(); // legacy DELTA removed
        assertThat(RelayFrameType.fromByte((byte) 0x7F)).isNull();
    }
}
