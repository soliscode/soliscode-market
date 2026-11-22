/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

/// Metrics counters for the EOD module.
///
/// No-op in metrics-disabled mode. Wired by market-app with actual counter slots.
public class EodMetrics {

    @SuppressWarnings("UnusedVariable") // enabled flag, read once metric registry wiring lands
    private final boolean enabled;

    /// Creates a disabled metrics instance.
    public EodMetrics() { this.enabled = false; }

    /// Creates a metrics instance with the given enabled state.
    ///
    /// @param enabledArg whether metrics recording is active
    public EodMetrics(final boolean enabledArg) { this.enabled = enabledArg; }

    /// Increments the fills-accumulated counter.
    public void incrementFillsAccumulated()      { /* increment if enabled */ }

    /// Increments the busts-applied counter.
    public void incrementBustsApplied()          { /* increment if enabled */ }

    /// Increments the corrections-applied counter.
    public void incrementCorrectionsApplied()    { /* increment if enabled */ }

    /// Increments the settlement-files-written counter.
    public void incrementSettlementFilesWritten() { /* increment if enabled */ }

    /// Records the EOD processing duration.
    ///
    /// @param ms duration in milliseconds
    public void recordProcessingDurationMs(final long ms) { /* record if enabled */ }
}
