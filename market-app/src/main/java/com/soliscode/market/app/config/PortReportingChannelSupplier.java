/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.util.function.IntConsumer;

import org.jspecify.annotations.Nullable;

import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.framer.DefaultTcpChannelSupplier;

/// T-0270: Artio's TCP channel supplier, reporting the port its acceptor bound. An engine
/// configured with port `0` binds a free port the operating system chooses, and Artio does not
/// expose it; this supplier reads it from the listening channel after each bind.
///
/// Artio keeps the listening channel in a private field of [DefaultTcpChannelSupplier]
/// (`listeningChannel`); it is read through a [VarHandle]. `PortReportingChannelSupplierTest`
/// fails if an Artio upgrade renames it.
///
/// Thread safety: [#bind] runs on the engine's framer thread, or in the constructor when the
/// engine binds at start.
final class PortReportingChannelSupplier extends DefaultTcpChannelSupplier {

    private static final VarHandle LISTENING_CHANNEL = listeningChannelHandle();

    private final IntConsumer onBound;

    /// Creates the supplier; if the engine binds at start, the port is reported here.
    ///
    /// @param configuration the engine's configuration
    /// @param onBoundArg told the port after each bind
    PortReportingChannelSupplier(final EngineConfiguration configuration, final IntConsumer onBoundArg) {
        super(configuration);
        this.onBound = onBoundArg;
        // The superclass constructor binds before this field is set (bindAtStartup).
        report();
    }

    @Override
    public void bind() throws IOException {
        super.bind();
        report();
    }

    private void report() {
        // Null while the superclass constructor runs: the constructor reports once it is set.
        @Nullable IntConsumer listener = onBound;
        if (listener == null) {
            return;
        }
        ServerSocketChannel channel = (ServerSocketChannel) LISTENING_CHANNEL.get(this);
        if (channel == null) {
            return;
        }
        try {
            SocketAddress address = channel.getLocalAddress();
            if (address instanceof InetSocketAddress inet) {
                listener.accept(inet.getPort());
            }
        } catch (final IOException e) {
            throw new IllegalStateException("Could not read the port the acceptor bound", e);
        }
    }

    private static VarHandle listeningChannelHandle() {
        try {
            return MethodHandles.privateLookupIn(DefaultTcpChannelSupplier.class, MethodHandles.lookup())
                    .findVarHandle(DefaultTcpChannelSupplier.class, "listeningChannel", ServerSocketChannel.class);
        } catch (final ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
