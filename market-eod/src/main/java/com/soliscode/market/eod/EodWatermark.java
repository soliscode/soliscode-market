package com.soliscode.market.eod;

import java.time.LocalDate;

/// Interface for reading and writing the durable flat-file watermark that records the last event
/// log position committed by EodProcessor for the current business day.
///
/// Thread safety: single-threaded; called only from EodProcessor.
public interface EodWatermark {

    /// Returns the last committed event log position for the given business date.
    /// Returns -1 if no watermark has been written for this business date.
    ///
    /// @param businessDate the business date to look up
    /// @return the last committed position, or -1 if none exists
    long lastCommittedPosition(LocalDate businessDate);

    /// Writes the watermark atomically (temp-then-rename).
    /// Called exactly once per successful EOD run, concurrently with the settlement file rename.
    ///
    /// @param businessDate the business date being watermarked
    /// @param position the event log position to record
    void writeAtomic(LocalDate businessDate, long position);
}
