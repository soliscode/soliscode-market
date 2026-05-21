package com.soliscode.market.transport.frame;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class FrameCodecTest {

    @Test
    void should_writePayloadSize_when_writeHeaderCalled() {
        ByteBuffer buf = ByteBuffer.allocate(64);
        FrameCodec.writeHeader(buf, 72);
        assertThat(buf.getInt(0)).isEqualTo(72);
    }

    @Test
    void should_readPayloadSize_when_headerPresent() {
        ByteBuffer buf = ByteBuffer.allocate(64);
        buf.putInt(72);
        buf.flip();
        assertThat(FrameCodec.readHeader(buf)).isEqualTo(72);
    }

    @Test
    void should_returnNegativeOne_when_bufferHasFewerThan4Bytes() {
        ByteBuffer buf = ByteBuffer.allocate(3);
        buf.put((byte) 0);
        buf.put((byte) 0);
        buf.put((byte) 1);
        buf.flip();
        assertThat(FrameCodec.readHeader(buf)).isEqualTo(-1);
    }

    @Test
    void should_readZeroPayloadSize_when_headerIsZero() {
        ByteBuffer buf = ByteBuffer.allocate(8);
        buf.putInt(0);
        buf.flip();
        assertThat(FrameCodec.readHeader(buf)).isEqualTo(0);
    }

    @Test
    void should_writeMaxInt_when_maxPayloadSize() {
        ByteBuffer buf = ByteBuffer.allocate(8);
        FrameCodec.writeHeader(buf, Integer.MAX_VALUE);
        ByteBuffer readBuf = ByteBuffer.allocate(8);
        readBuf.putInt(Integer.MAX_VALUE);
        readBuf.flip();
        assertThat(FrameCodec.readHeader(readBuf)).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void should_writeMinimumPayload_when_size1() {
        ByteBuffer buf = ByteBuffer.allocate(8);
        FrameCodec.writeHeader(buf, 1);
        assertThat(buf.getInt(0)).isEqualTo(1);
    }

    @Test
    void should_notAdvancePosition_when_writeHeader() {
        ByteBuffer buf = ByteBuffer.allocate(64);
        int posBefore = buf.position();
        FrameCodec.writeHeader(buf, 42);
        assertThat(buf.position()).isEqualTo(posBefore);
    }

    @Test
    void should_advancePosition_when_readHeader() {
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
