/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.List;
import java.util.function.BooleanSupplier;

import org.agrona.MutableDirectBuffer;

import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

/// T-0266 — a channel that publishes only while `open` says so: the SBE snapshot channel of a
/// venue whose market data several processes publish, sent by the holder of line A only, so that
/// the channel has one publisher. Messages are numbered by the wrapped channel whether published
/// or not.
public final class GatedChannelBinding implements MdSbeChannelBinding {

    private final MdSbeChannelBinding delegate;
    private final BooleanSupplier open;

    /// Wraps a channel.
    ///
    /// @param delegateArg the channel
    /// @param openArg whether to publish
    public GatedChannelBinding(final MdSbeChannelBinding delegateArg, final BooleanSupplier openArg) {
        this.delegate = delegateArg;
        this.open = openArg;
    }

    @Override
    public String channelName() {
        return delegate.channelName();
    }

    @Override
    public MdSbeTransportKind kind() {
        return delegate.kind();
    }

    @Override
    public long nextSeqNum() {
        return delegate.nextSeqNum();
    }

    @Override
    public void publish(final MutableDirectBuffer buffer, final int offset, final int length) {
        if (open.getAsBoolean()) {
            delegate.publish(buffer, offset, length);
        }
    }

    @Override
    public List<String> endpoints() {
        return delegate.endpoints();
    }
}
