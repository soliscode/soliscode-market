/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;

/// ADR 065 (T-0310): the RFQ engine's inbound queue for the session layer's tests: it takes commands until
/// it holds [#room] of them, then refuses (a full queue), never blocking.
final class BoundedRfqTransport implements Transport<RfqCommand, RfqEvent> {

    private final List<RfqCommand> taken = new ArrayList<>();
    private int room;

    BoundedRfqTransport(final int roomArg) {
        this.room = roomArg;
    }

    /// Makes room for more commands.
    void room(final int more) {
        room += more;
    }

    /// The commands the queue took, in order.
    List<RfqCommand> taken() {
        return taken;
    }

    /// The command types the queue took, in order.
    List<Integer> types() {
        return taken.stream().map(RfqCommand::commandType).toList();
    }

    @Override
    public boolean send(final RfqCommand command) {
        if (room <= 0) {
            return false;
        }
        room--;
        taken.add(command);
        return true;
    }

    @Override
    public @Nullable RfqEvent poll() {
        return null;
    }

    @Override
    public int drain(final Consumer<RfqEvent> handler, final int limit) {
        return 0;
    }

    @Override
    public void close() {
        // nothing held
    }
}
