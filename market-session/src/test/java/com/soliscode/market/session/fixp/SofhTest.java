/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 FXS-2: a frame starts with a big-endian SOFH whose encoding type is SBE 1.0
/// little-endian and whose length lies between the shortest frame and the maximum.
@Tag("unit")
class SofhTest {

    private static final int MAX = 4096;
    private static final int OFFSET = 3;

    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[MAX + 64]);

    @Test
    @DisplayName("the header is written big-endian, so the encoding type's bytes are EB 50")
    void writesBigEndian() {
        Sofh.write(buffer, OFFSET, 300);
        assertThat(buffer.getInt(OFFSET, ByteOrder.BIG_ENDIAN)).isEqualTo(300);
        assertThat(buffer.getByte(OFFSET + 4)).isEqualTo((byte) 0xEB);
        assertThat(buffer.getByte(OFFSET + 5)).isEqualTo((byte) 0x50);
        assertThat(Sofh.frameLength(buffer, OFFSET, 300, MAX)).isEqualTo(300);
    }

    @Test
    @DisplayName("fewer bytes than the header, or than the frame, are incomplete")
    void incomplete() {
        Sofh.write(buffer, OFFSET, 100);
        assertThat(Sofh.frameLength(buffer, OFFSET, Sofh.HEADER_LENGTH - 1, MAX)).isEqualTo(Sofh.INCOMPLETE);
        assertThat(Sofh.frameLength(buffer, OFFSET, Sofh.HEADER_LENGTH, MAX)).isEqualTo(Sofh.INCOMPLETE);
        assertThat(Sofh.frameLength(buffer, OFFSET, 99, MAX)).isEqualTo(Sofh.INCOMPLETE);
        assertThat(Sofh.frameLength(buffer, OFFSET, 250, MAX)).isEqualTo(100);
    }

    @Test
    @DisplayName("another encoding type is invalid as soon as the header has arrived")
    void otherEncodingType() {
        Sofh.write(buffer, OFFSET, 100);
        buffer.putShort(OFFSET + 4, (short) 0x5BE0, ByteOrder.BIG_ENDIAN);
        assertThat(Sofh.frameLength(buffer, OFFSET, Sofh.HEADER_LENGTH, MAX)).isEqualTo(Sofh.INVALID);
        buffer.putShort(OFFSET + 4, (short) 0x50EB, ByteOrder.BIG_ENDIAN);
        assertThat(Sofh.frameLength(buffer, OFFSET, Sofh.HEADER_LENGTH, MAX)).isEqualTo(Sofh.INVALID);
    }

    @Test
    @DisplayName("a length below the shortest frame or above the maximum is invalid")
    void lengthBounds() {
        Sofh.write(buffer, OFFSET, Sofh.MIN_FRAME_LENGTH - 1);
        assertThat(Sofh.frameLength(buffer, OFFSET, MAX, MAX)).isEqualTo(Sofh.INVALID);
        Sofh.write(buffer, OFFSET, Sofh.MIN_FRAME_LENGTH);
        assertThat(Sofh.frameLength(buffer, OFFSET, MAX, MAX)).isEqualTo(Sofh.MIN_FRAME_LENGTH);
        Sofh.write(buffer, OFFSET, MAX);
        assertThat(Sofh.frameLength(buffer, OFFSET, MAX, MAX)).isEqualTo(MAX);
        Sofh.write(buffer, OFFSET, MAX + 1);
        assertThat(Sofh.frameLength(buffer, OFFSET, Sofh.HEADER_LENGTH, MAX)).isEqualTo(Sofh.INVALID);
    }

    @Test
    @DisplayName("a length with the top bit set is read unsigned, and is invalid")
    void unsignedLength() {
        Sofh.write(buffer, OFFSET, 100);
        buffer.putInt(OFFSET, 0x8000_0064, ByteOrder.BIG_ENDIAN);
        assertThat(Sofh.frameLength(buffer, OFFSET, Sofh.HEADER_LENGTH, MAX)).isEqualTo(Sofh.INVALID);
    }
}
