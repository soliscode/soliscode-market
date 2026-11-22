/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingCommandLogger;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PollIdle;
import com.soliscode.market.api.Transport;

/// The event loop of one matching thread (T-0202).
///
/// Drains the inbound command transport, numbers each command one past the last sequence the
/// instruments have seen, writes it to the command log, and dispatches it through
/// [MatchingInstruments] to the processor of its instrument (or every processor, for fan-out
/// commands). This replaces each `InstrumentProcessor` running its own loop, which only worked
/// while one processor held every instrument.
///
/// Thread safety: [#run] is the matching thread; [#stop] may be called from any thread.
public final class MatchingShard implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingShard.class);

    private static final int DRAIN_LIMIT = 256;

    private final int shardIndex;
    private final MatchingInstruments instruments;
    private final Transport<MatchingCommand, MatchingEvent> inboundTransport;
    private final @Nullable MatchingCommandLogger commandLogger;

    private volatile boolean running = true;
    /// T-0210: takes venue snapshots between command batches; `null` without persistence.
    private volatile @Nullable VenueSnapshotter snapshotter;

    /// Creates the loop.
    ///
    /// @param shardIndexArg this shard's index (thread name suffix)
    /// @param instrumentsArg the instruments this shard owns
    /// @param inboundTransportArg the matching-side transport commands arrive on
    /// @param commandLoggerArg writes each command to the command log before it is applied; `null`
    ///        without persistence
    public MatchingShard(final int shardIndexArg, final MatchingInstruments instrumentsArg,
            final Transport<MatchingCommand, MatchingEvent> inboundTransportArg,
            final @Nullable MatchingCommandLogger commandLoggerArg) {
        this.shardIndex = shardIndexArg;
        this.instruments = instrumentsArg;
        this.inboundTransport = inboundTransportArg;
        this.commandLogger = commandLoggerArg;
    }

    /// Returns this shard's index.
    ///
    /// @return the index
    public int shardIndex() {
        return shardIndex;
    }

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void run() {
        // The matching-side transport may be an adapter whose drain() hands out MatchingCommand
        // objects despite its Consumer<MatchingEvent> signature; a raw consumer avoids a CCE from
        // the lambda bootstrap checkcast (same as InstrumentProcessor.run).
        Consumer rawHandler = cmd -> {
            try {
                onCommand((MatchingCommand) cmd);
            } catch (final RuntimeException e) {
                LOG.error("Error processing command on shard {}", shardIndex, e);
            }
        };
        // T-0206: publish every instrument's current state before the first command.
        instruments.start();
        PollIdle.Idler idler = PollIdle.newIdler();
        while (running) {
            pollPromotions();
            int drained = inboundTransport.drain(rawHandler, DRAIN_LIMIT);
            VenueSnapshotter snapshots = snapshotter;
            if (snapshots != null) {
                snapshots.maybeSnapshot(); // between batches: no command is in flight
            }
            idler.idle(drained);
        }
        inboundTransport.drain(rawHandler, Integer.MAX_VALUE);
    }

    /// T-0210: sets the snapshotter this loop calls between command batches.
    ///
    /// @param snapshotterArg the snapshotter, or `null` for none
    public void setSnapshotter(final @Nullable VenueSnapshotter snapshotterArg) {
        this.snapshotter = snapshotterArg;
    }

    /// Signals the loop to stop after draining the remaining commands.
    public void stop() {
        running = false;
    }

    /// Numbers, logs and dispatches one command. Package-private for tests.
    ///
    /// @param command the command
    void onCommand(final MatchingCommand command) {
        long seqNo = instruments.lastSequence() + 1;
        MatchingCommandLogger logger = commandLogger;
        if (logger != null) {
            logger.log(seqNo, command);
        }
        instruments.dispatch(seqNo, command);
    }

    private void pollPromotions() {
        InstrumentProcessor[] processors = instruments.all();
        for (int i = 0; i < processors.length; i++) {
            processors[i].pollPromotion();
        }
    }
}
