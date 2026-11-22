/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/// T-0309 (RQ-9): the best-execution records audit keeps, read back for the admin API. Records carry
/// their client ids ([RfqBestExecution#withClientIds]).
///
/// Thread safety: implementations are safe for concurrent reads.
public interface RfqBestExecutionRecords {

    /// The record of an RFQ: the latest complete one with the id, else the latest incomplete one
    /// (without persistence RFQ ids start again in each run; [RfqBestExecution#venueStartTimeMs] tells
    /// which run a record is from).
    ///
    /// @param rfqId the venue's RFQ id
    /// @return the record, or empty when none is kept
    /// @throws ReadFailedException when the store cannot be read
    Optional<RfqBestExecution> find(long rfqId);

    /// A page of the records of a trading date, in end order; an RFQ's incomplete record is left out
    /// where its complete one is kept the same day.
    ///
    /// @param date the trading date
    /// @param offset how many records to skip
    /// @param limit the most to return
    /// @return the page
    /// @throws ReadFailedException when the store cannot be read
    Page forDate(LocalDate date, int offset, int limit);

    /// A page of records.
    ///
    /// @param records the records
    /// @param more whether more follow
    record Page(List<RfqBestExecution> records, boolean more) {

        /// Copies the list.
        public Page {
            records = List.copyOf(records);
        }
    }

    /// The store could not be read (an I/O or SQL error).
    final class ReadFailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /// Creates the exception.
        ///
        /// @param message what failed
        /// @param cause the cause
        public ReadFailedException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }
}
