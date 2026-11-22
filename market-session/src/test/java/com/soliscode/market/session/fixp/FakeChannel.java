/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/// A non-blocking channel in memory: what the client sends is delivered to the venue's reads, and
/// what the venue writes is kept, up to a write budget (a socket that takes only so much).
final class FakeChannel implements ByteChannel {

    private final UnsafeBuffer inbound = new UnsafeBuffer(new byte[1 << 20]);
    private final UnsafeBuffer outbound = new UnsafeBuffer(new byte[1 << 22]);
    private int inboundStart;
    private int inboundEnd;
    private int outboundEnd;
    private long writeBudget = Long.MAX_VALUE;
    private boolean open = true;
    private boolean endOfStream;
    private boolean failing;

    void deliver(final DirectBuffer buffer, final int offset, final int length) {
        inbound.putBytes(inboundEnd, buffer, offset, length);
        inboundEnd += length;
    }

    /// Takes the bytes delivered and not yet read.
    byte[] takeDelivered() {
        byte[] bytes = new byte[inboundEnd - inboundStart];
        inbound.getBytes(inboundStart, bytes);
        inboundStart = inboundEnd;
        return bytes;
    }

    void endOfStream() {
        endOfStream = true;
    }

    void failing() {
        failing = true;
    }

    void writeBudget(final long bytes) {
        writeBudget = bytes;
    }

    UnsafeBuffer written() {
        return outbound;
    }

    int writtenLength() {
        return outboundEnd;
    }

    @Override
    public int read(final ByteBuffer dst) throws IOException {
        if (failing) {
            throw new IOException("reset");
        }
        if (inboundStart == inboundEnd) {
            return endOfStream ? -1 : 0;
        }
        int n = Math.min(dst.remaining(), inboundEnd - inboundStart);
        for (int i = 0; i < n; i++) {
            dst.put(inbound.getByte(inboundStart + i));
        }
        inboundStart += n;
        return n;
    }

    @Override
    public int write(final ByteBuffer src) throws IOException {
        if (failing) {
            throw new IOException("broken pipe");
        }
        int n = (int) Math.min(src.remaining(), writeBudget);
        for (int i = 0; i < n; i++) {
            outbound.putByte(outboundEnd++, src.get());
        }
        writeBudget -= n;
        return n;
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public void close() {
        open = false;
    }
}
