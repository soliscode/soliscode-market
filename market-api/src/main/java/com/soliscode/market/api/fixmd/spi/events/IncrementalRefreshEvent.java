/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi.events;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.InstrumentReference;

/// Read-only view handed to
/// [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin#encodeIncrementalRefreshBody]
/// for each per-instrument book-delta event.
public interface IncrementalRefreshEvent {

    /// Returns the instrument identifier this delta covers.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Returns the FIX `Symbol (55)` string for the instrument.
    ///
    /// @return the instrument symbol; never `null`
    CharSequence symbol();

    /// The instrument's reference data (Feature 041 RD-5), written after `Symbol (55)` as
    /// SecurityID, SecurityIDSource, SecurityType, MaturityDate, IssueDate and CouponRate. The
    /// default has none, and an event without any is encoded as before.
    ///
    /// @return the reference data; never `null`, [InstrumentReference#NONE] when there is none
    default InstrumentReference reference() {
        return InstrumentReference.NONE;
    }

    /// Returns the per-instrument monotonic `RptSeq` value to emit (FIX tag 83).
    ///
    /// @return the report sequence number
    long rptSeq();

    /// Returns the book delta (add / update / delete entries). The returned view is
    /// a flyweight and MUST NOT be retained past the SPI call return.
    ///
    /// @return the delta view
    BookDelta delta();

    /// Returns the event-emit time in nanoseconds since the Unix epoch.
    ///
    /// @return the sending-time timestamp
    long sendingTimeNanos();

    /// Returns the opaque plugin-local subscription state, or `null`.
    ///
    /// @return the per-subscription plugin state, or `null`
    @Nullable Object pluginLocalState();
}
