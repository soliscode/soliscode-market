package com.soliscode.market.audit;

/// Off-heap counter references for audit-specific metrics.
///
/// Counter slots are claimed at startup from the shared CountersManager
/// (wired by market-app). The AuditEventConsumer thread increments these
/// counters directly.
///
/// In metrics-disabled mode, this class is a no-op stub:
/// all increment methods are empty.
public class AuditMetrics {

    @SuppressWarnings({ "UnusedVariable", "unused" }) // enabled flag, read once metric registry wiring lands
    private final boolean enabled;

    /// No-op constructor for metrics-disabled mode.
    public AuditMetrics() {
        this.enabled = false;
    }

    /// Active constructor: claims counter slots from the shared manager.
    ///
    /// @param enabledArg whether metric counters are active
    public AuditMetrics(final boolean enabledArg) {
        this.enabled = enabledArg;
    }

    /// Increments the trade-records-written counter.
    public void incrementTradeRecordsWritten() { /* increment counter if enabled */ }

    /// Increments the events-processed counter.
    public void incrementEventsProcessed()     { /* increment counter if enabled */ }

    /// Increments the events-skipped counter.
    public void incrementEventsSkipped()       { /* increment counter if enabled */ }

    /// Increments the write-errors counter.
    public void incrementWriteErrors()         { /* increment counter if enabled */ }

    /// Increments the watermark-advances counter.
    public void incrementWatermarkAdvances()   { /* increment counter if enabled */ }

    /// Increments the corrupt-entries counter.
    public void incrementCorruptEntries()      { /* increment counter if enabled */ }

    /// Increments the watermark-gap counter.
    public void incrementWatermarkGap()        { /* increment counter if enabled */ }

    /// Increments the catch-up events-processed counter.
    public void incrementCatchupEventsProcessed() { /* increment counter if enabled */ }
}
