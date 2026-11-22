/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.ExpandableArrayBuffer;
import org.agrona.MutableDirectBuffer;

import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

/// Test- and M3-stage {@link MdSbeChannelBinding} that retains each published
/// buffer as a copy in an in-memory list. Used by unit tests + by M3's
/// default plugin until M5 wires real Aeron publications.
///
/// **Not for production:** every publish allocates a byte array copy
/// of the buffer slice. Real plugins use Aeron `Publication.offer` or
/// equivalent zero-copy publish paths.
public final class InMemoryChannelBinding implements MdSbeChannelBinding {

    private final String channelName;
    private final MdSbeTransportKind kind;
    private final AtomicLong seq = new AtomicLong(0);
    private final List<byte[]> published = Collections.synchronizedList(new ArrayList<>());

    /// Creates an in-memory channel with the given name and transport kind.
    ///
    /// @param channelNameArg channel name
    /// @param kindArg transport kind (used only for reporting)
    public InMemoryChannelBinding(final String channelNameArg, final MdSbeTransportKind kindArg) {
        this.channelName = channelNameArg;
        this.kind = kindArg;
    }

    @Override
    public String channelName() {
        return channelName;
    }

    @Override
    public MdSbeTransportKind kind() {
        return kind;
    }

    @Override
    public long nextSeqNum() {
        return seq.incrementAndGet();
    }

    @Override
    public void publish(final MutableDirectBuffer buffer, final int offset, final int length) {
        byte[] copy = new byte[length];
        buffer.getBytes(offset, copy);
        published.add(copy);
    }

    /// Returns the list of byte arrays captured by `publish()`. Each
    /// element is a defensive copy of the buffer slice. Read-only view.
    ///
    /// @return captured publications in publish order
    public List<byte[]> captured() {
        synchronized (published) {
            return new ArrayList<>(published);
        }
    }

    /// Returns a fresh `ExpandableArrayBuffer` wrapping the most-recent
    /// captured publication. Convenience for tests that want to decode
    /// the last message directly.
    ///
    /// @return buffer wrapping the last published bytes
    /// @throws IllegalStateException if no publication has occurred
    public MutableDirectBuffer lastAsBuffer() {
        synchronized (published) {
            if (published.isEmpty()) {
                throw new IllegalStateException("No publications captured");
            }
            byte[] last = published.get(published.size() - 1);
            ExpandableArrayBuffer buf = new ExpandableArrayBuffer(last.length);
            buf.putBytes(0, last);
            return buf;
        }
    }

    /// Clears all captured publications. Useful between test scenarios.
    public void clear() {
        synchronized (published) {
            published.clear();
        }
    }
}
