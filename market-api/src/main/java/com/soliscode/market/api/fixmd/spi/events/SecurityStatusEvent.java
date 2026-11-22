/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi.events;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.InstrumentReference;

/// Read-only view handed to
/// [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin#encodeSecurityStatusBody]
/// for each per-instrument trading-state change.
public interface SecurityStatusEvent {

    /// Returns the instrument identifier this status applies to.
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

    /// Returns the FIX `SecurityTradingStatus (326)` value.
    ///
    /// T-0035: widened from `char` to `int` so the full FIX 326 vocabulary
    /// (including two-digit values 17/18/20/21/22/23) round-trips through the
    /// plugin SPI. Existing single-digit values (`'0'`/`'1'`/`'2'`) keep their
    /// numeric meaning — callers must now pass the numeric tag value, not the
    /// digit character.
    ///
    /// @return the trading-status numeric code
    int tradingStatus();

    /// Returns the FIX `HaltReasonInt (327)` code to emit alongside `326`, or
    /// `0` if no reason should be emitted. T-0035: separate from
    /// [#halt()]'s pre-existing `HaltContext` (which carries an end-of-day /
    /// halt-cycle bundle); this lets the broadcaster pass a per-transition
    /// reason without constructing a full context object.
    ///
    /// @return the halt-reason code, or `0` for no-emit
    default int haltReason() {
        return 0;
    }

    /// Returns the additional halt context when this event is part of a halt or
    /// end-of-day cycle; non-null on halt / EOD per the F-038 design.
    ///
    /// @return the halt context, or `null` if not a halt-time event
    @Nullable HaltContext halt();

    /// Returns the event-emit time in nanoseconds since the Unix epoch.
    ///
    /// @return the sending-time timestamp
    long sendingTimeNanos();

    /// Returns the opaque plugin-local subscription state, or `null`.
    ///
    /// @return the per-subscription plugin state, or `null`
    @Nullable Object pluginLocalState();
}
