/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

/// Where settlement reads the venue's fills, busts and corrections from (T-0246).
///
/// Thread safety: thread-safe; each reader it opens belongs to the thread that opened it.
interface SettlementRecords {

    /// Opens a reader on the records after `position`.
    ///
    /// @param position a record position, or 0 for the start
    /// @return the reader; the caller closes it
    SettlementRecordReader openAfter(long position);

    /// The position of the last event held now.
    ///
    /// @return that position, or 0 if there is none
    long lastPosition();

    /// Whether the records outlive the process.
    ///
    /// @return `true` if a restart finds them again
    boolean isDurable();

    /// Leaves out, from now on, every record held now. For the reset between system tests.
    void reset();
}
