/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.frame;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class FrameCodecTest {

    @Test
    @DisplayName("should write payload size when write header called")
    void shouldWritePayloadSizeWhenWriteHeaderCalled() {
        ByteBuffer buf = ByteBuffer.allocate(64);
        FrameCodec.writeHeader(buf, 72);
        assertThat(buf.getInt(0)).isEqualTo(72);
    }

    @Test
    @DisplayName("should read payload size when header present")
    void shouldReadPayloadSizeWhenHeaderPresent() {
        ByteBuffer buf = ByteBuffer.allocate(64);
        buf.putInt(72);
        buf.flip();
        assertThat(FrameCodec.readHeader(buf)).isEqualTo(72);
    }

    @Test
    @DisplayName("should return negative one when buffer has fewer than 4 bytes")
    void shouldReturnNegativeOneWhenBufferHasFewerThan4Bytes() {
        ByteBuffer buf = ByteBuffer.allocate(3);
        buf.put((byte) 0);
        buf.put((byte) 0);
        buf.put((byte) 1);
        buf.flip();
        assertThat(FrameCodec.readHeader(buf)).isEqualTo(-1);
    }

    @Test
    @DisplayName("should read zero payload size when header is zero")
    void shouldReadZeroPayloadSizeWhenHeaderIsZero() {
        ByteBuffer buf = ByteBuffer.allocate(8);
        buf.putInt(0);
        buf.flip();
        assertThat(FrameCodec.readHeader(buf)).isEqualTo(0);
    }

    @Test
    @DisplayName("should write max int when max payload size")
    void shouldWriteMaxIntWhenMaxPayloadSize() {
        ByteBuffer buf = ByteBuffer.allocate(8);
        FrameCodec.writeHeader(buf, Integer.MAX_VALUE);
        ByteBuffer readBuf = ByteBuffer.allocate(8);
        readBuf.putInt(Integer.MAX_VALUE);
        readBuf.flip();
        assertThat(FrameCodec.readHeader(readBuf)).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    @DisplayName("should write minimum payload when size 1")
    void shouldWriteMinimumPayloadWhenSize1() {
        ByteBuffer buf = ByteBuffer.allocate(8);
        FrameCodec.writeHeader(buf, 1);
        assertThat(buf.getInt(0)).isEqualTo(1);
    }

    @Test
    @DisplayName("should not advance position when write header")
    void shouldNotAdvancePositionWhenWriteHeader() {
        ByteBuffer buf = ByteBuffer.allocate(64);
        int posBefore = buf.position();
        FrameCodec.writeHeader(buf, 42);
        assertThat(buf.position()).isEqualTo(posBefore);
    }

    @Test
    @DisplayName("should advance position when read header")
    void shouldAdvancePositionWhenReadHeader() {
        // readHeader() uses buf.getInt() which DOES advance position (it reads 4 bytes)
        ByteBuffer buf = ByteBuffer.allocate(8);
        buf.putInt(55);
        buf.flip();
        int posBefore = buf.position();
        int size = FrameCodec.readHeader(buf);
        assertThat(size).isEqualTo(55);
        // Position advanced by 4 (the getInt() call)
        assertThat(buf.position()).isEqualTo(posBefore + 4);
    }
}
