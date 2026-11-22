/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.function.LongSupplier;

import org.agrona.concurrent.status.CountersManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Monitors sequencer log lag in standby role. Feature 012.
///
/// Periodically reads the sequencer log tail position via a `LongSupplier`
/// (backed by `SequencerLogTransport.tailSequenceNo()` at runtime) and compares
/// it to each `InstrumentProcessor.lastAppliedSeqNo`. Logs a warning and
/// increments a metric when lag exceeds the configured threshold.
///
/// Thread safety: runs on a background thread (T9 or dedicated); reads
/// `lastAppliedSeqNo` via volatile. Reads `tailSequenceNo()` from
/// the sequencer log transport (Chronicle Queue tailer position, thread-safe read).
public final class StandbyLagMonitor implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(StandbyLagMonitor.class);

    private final LongSupplier tailSequenceNoSupplier;
    private final InstrumentProcessor[] processors;
    private final long lagThreshold;
    private final long checkIntervalMs;
    private final CountersManager countersManager;
    private final int lagSequencesSlot;
    private final int lagAlertCounterSlot;
    private volatile boolean running = true;

    /// Creates a standby lag monitor.
    ///
    /// @param tailSequenceNoSupplierArg supplies the sequencer log tail
    ///                               (e.g. `SequencerLogTransport::tailSequenceNo`)
    /// @param processorsArg the matching processors to monitor
    /// @param lagThresholdArg maximum acceptable lag in sequence numbers before warning
    /// @param checkIntervalMsArg how often to check, in milliseconds
    /// @param countersManagerArg Agrona counters for off-heap metrics
    /// @param lagSequencesSlotArg counter slot for current lag gauge
    /// @param lagAlertCounterSlotArg counter slot for lag-threshold crossing events
    public StandbyLagMonitor(final LongSupplier tailSequenceNoSupplierArg,
                              final InstrumentProcessor[] processorsArg,
                              final long lagThresholdArg,
                              final long checkIntervalMsArg,
                              final CountersManager countersManagerArg,
                              final int lagSequencesSlotArg,
                              final int lagAlertCounterSlotArg) {
        this.tailSequenceNoSupplier = tailSequenceNoSupplierArg;
        this.processors = processorsArg;
        this.lagThreshold = lagThresholdArg;
        this.checkIntervalMs = checkIntervalMsArg;
        this.countersManager = countersManagerArg;
        this.lagSequencesSlot = lagSequencesSlotArg;
        this.lagAlertCounterSlot = lagAlertCounterSlotArg;
    }

    @Override
    public void run() {
        while (running) {
            try {
                Thread.sleep(checkIntervalMs);
                checkLag();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /// Reads the sequencer log tail and computes lag for each processor.
    /// Records the maximum lag across all processors in the Agrona counter
    /// and emits a WARN if any processor exceeds the threshold.
    public void checkLag() {
        long tailSeqNo = tailSequenceNoSupplier.getAsLong();
        long maxLag = 0;

        for (int i = 0; i < processors.length; i++) {
            if (processors[i] == null) {
                continue;
            }
            long applied = processors[i].lastAppliedSeqNo();
            long lag = tailSeqNo - applied;
            if (lag > maxLag) {
                maxLag = lag;
            }
            if (lag > lagThreshold) {
                LOG.warn("Standby lag {} sequences exceeds threshold {} for processor {}",
                         lag, lagThreshold, i);
                countersManager.setCounterValue(lagAlertCounterSlot,
                        countersManager.getCounterValue(lagAlertCounterSlot) + 1);
            }
        }
        countersManager.setCounterValue(lagSequencesSlot, maxLag);
    }

    /// Signals the monitor to stop.
    public void stop() {
        running = false;
    }
}
