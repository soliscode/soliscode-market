/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.Duration;
import java.time.LocalDate;

/// Settles a business date for the end-of-day run (Feature 029 Rules EOD-2 and EOD-4 to EOD-6).
///
/// T-0599 (ADR 062): the date's records in each source are found from the source's own day-end records
/// ([DayEnds]): the controller waits until every source has the record that ends the date (the run has just
/// sent the close, and its records come back after every command before it), then has the processor settle it.
/// Nothing is saved: a date settled again reads the same records.
///
/// Thread safety: called by the end-of-day run, which serialises its runs.
public class EodController {

    private final EodProcessor eodProcessor;
    private final Duration timeout;

    /// Creates the controller.
    ///
    /// @param eodProcessorArg reads a date's events and writes its settlement file
    /// @param timeoutArg how long to wait for every source's day-end record of a date
    public EodController(final EodProcessor eodProcessorArg, final Duration timeoutArg) {
        this.eodProcessor = eodProcessorArg;
        this.timeout = timeoutArg;
    }

    /// Settles `businessDate`.
    ///
    /// @param businessDate the business date
    /// @param firstSettled the first date settlement settles (ADR 061, section 3)
    /// @throws IllegalStateException if a source's day-end record of the date is not there in time, or a source
    ///         does not hold every record the file needs; the run then fails and can be started again
    public void settle(final LocalDate businessDate, final LocalDate firstSettled) {
        int missing = eodProcessor.awaitEnds(businessDate, timeout);
        if (missing >= 0) {
            throw new IllegalStateException("no day-end record of " + businessDate
                    + " reached the settlement records of source " + missing + " in time");
        }
        eodProcessor.run(businessDate, firstSettled);
    }

    /// How long a settlement waits for every source's day-end record of a date.
    ///
    /// @return the timeout
    public Duration timeout() {
        return timeout;
    }

    /// T-0523 (ADR 061, section 3): whether a business date is settled.
    ///
    /// @param businessDate the date
    /// @param firstSettled the first date settlement settles
    /// @return `true` if it is settled
    public boolean isSettled(final LocalDate businessDate, final LocalDate firstSettled) {
        return eodProcessor.isSettled(businessDate, firstSettled);
    }
}
