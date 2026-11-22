/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.marketdata;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntUnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0266 — the system tests' stand-in for the operator's load balancer in front of a scaled-out
/// market-data layer: one listening port per slot, each connection forwarded to the port of the
/// process that holds the slot when the client connects (a balancer's health check, here a lookup
/// through `holderPort`). A connection whose process goes away is closed, as a balancer's is; the
/// client connects again and reaches the slot's new holder.
public final class SlotForwarder implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SlotForwarder.class);

    private final List<ServerSocket> listeners = new ArrayList<>();
    private final List<Socket> open = new CopyOnWriteArrayList<>();
    private final IntUnaryOperator holderPort;
    private final String host;
    private volatile boolean running = true;

    /// Opens a listening port for each slot.
    ///
    /// @param hostArg the processes' host
    /// @param slotBasePort the port of slot 0; slot `s` listens on `slotBasePort + s`
    /// @param slots how many slots
    /// @param holderPortArg the port of the process holding a slot, or -1 if none does
    /// @throws IOException if a port cannot be opened
    public SlotForwarder(final String hostArg, final int slotBasePort, final int slots,
            final IntUnaryOperator holderPortArg) throws IOException {
        this.host = hostArg;
        this.holderPort = holderPortArg;
        for (int slot = 0; slot < slots; slot++) {
            ServerSocket listener = new ServerSocket();
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(hostArg, slotBasePort + slot));
            listeners.add(listener);
            int s = slot;
            Thread acceptor = new Thread(() -> accept(listener, s), "slot-forwarder-" + slot);
            acceptor.setDaemon(true);
            acceptor.start();
        }
    }

    private void accept(final ServerSocket listener, final int slot) {
        while (running) {
            Socket client;
            try {
                client = listener.accept();
            } catch (final IOException e) {
                return;
            }
            int port = holderPort.applyAsInt(slot);
            Socket backend = new Socket();
            try {
                if (port < 0) {
                    throw new IOException("no holder");
                }
                backend.connect(new InetSocketAddress(host, port), 2_000);
            } catch (final IOException e) {
                LOG.info("Slot {}: no process to forward to ({}); connection closed", slot, e.getMessage());
                close(client);
                close(backend);
                continue;
            }
            LOG.info("Slot {}: forwarding a connection to port {}", slot, port);
            open.add(client);
            open.add(backend);
            pipe(client, backend, "slot-" + slot + "-up");
            pipe(backend, client, "slot-" + slot + "-down");
        }
    }

    private void pipe(final Socket from, final Socket to, final String name) {
        Thread t = new Thread(() -> {
            byte[] buffer = new byte[64 * 1024];
            try {
                InputStream in = from.getInputStream();
                OutputStream out = to.getOutputStream();
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            } catch (final IOException e) {
                // either side closed
            } finally {
                close(from);
                close(to);
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    private void close(final Socket socket) {
        open.remove(socket);
        try {
            socket.close();
        } catch (final IOException e) {
            // closing
        }
    }

    @Override
    public void close() {
        running = false;
        for (final ServerSocket listener : listeners) {
            try {
                listener.close();
            } catch (final IOException e) {
                // closing
            }
        }
        for (final Socket socket : open) {
            close(socket);
        }
    }
}
