/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi.events;

import java.util.OptionalInt;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.InstrumentReference;

/// Read-only view handed to
/// [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin#encodeSnapshotFullRefreshBody]
/// when the platform needs a full-refresh body for one subscriber.
public interface SnapshotEvent {

    /// Returns the instrument identifier this snapshot covers.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Returns the FIX `Symbol (55)` string for the instrument. Plugins that
    /// emit `Symbol` (FIX 4.4) write this value directly to the wire; plugins
    /// that emit `SecurityID (48)` use [#instrumentId()] instead.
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

    /// Returns the per-instrument monotonic `RptSeq` value to emit on the wire
    /// (FIX tag 83).
    ///
    /// @return the report sequence number
    long rptSeq();

    /// Returns a level-indexed read-only view of the bid and ask depth at the time
    /// the event was published. The returned view is a flyweight and MUST NOT be
    /// retained past the SPI call return.
    ///
    /// @return the depth view
    BookChanged depth();

    /// Returns the event-emit time in nanoseconds since the Unix epoch (not the
    /// framing time).
    ///
    /// @return the sending-time timestamp
    long sendingTimeNanos();

    /// Returns the FIX `SecurityTradingStatus (326)` value packed as an `int` when
    /// this snapshot is being dispatched as part of a halt or end-of-day cycle;
    /// empty otherwise. The encoder casts the value back to `char` when emitting it.
    ///
    /// @return the halt-status code, or empty if not a halt-time snapshot
    OptionalInt haltStatus();

    /// Returns the opaque plugin-local subscription state previously produced by
    /// [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin#parseDialectMdReqExtensions],
    /// or `null` if the plugin returned `null` at subscription time.
    ///
    /// @return the per-subscription plugin state, or `null`
    @Nullable Object pluginLocalState();

    /// The id of the instrument's last trade, or `0` when the snapshot carries no trade entry:
    /// either nothing has traded, or this subscriber did not ask for trades (T-0216). When
    /// non-zero, the last trade is written as the snapshot's final entry (`MDEntryType=2`). A
    /// dialect writes the id itself only if its snapshot entries have a field for it (FIX 4.4
    /// has none).
    ///
    /// @return the last trade's id, or `0` for none
    default long lastTradeId() {
        return 0L;
    }

    /// The last trade's price (fixed-point at `PriceScale.UNIT` (× 10⁹)). Meaningful only when [#lastTradeId] is
    /// non-zero.
    ///
    /// @return the last trade's price
    default long lastTradePrice() {
        return 0L;
    }

    /// The last trade's quantity. Meaningful only when [#lastTradeId] is non-zero.
    ///
    /// @return the last trade's quantity
    default long lastTradeQuantity() {
        return 0L;
    }

    /// T-0307 (ADR 049): the mark of the last trade's entry, as [TradePrintEvent#markTag]; `0` for
    /// none (an order-book trade).
    ///
    /// @return the tag, or `0`
    default int lastTradeMarkTag() {
        return 0;
    }

    /// T-0307: the value of the last trade's mark; empty when there is none.
    ///
    /// @return the value
    default CharSequence lastTradeMarkValue() {
        return "";
    }

    /// Whether the snapshot lists the book's price levels. `false` for a subscriber that asked
    /// for trades only: its snapshot carries the trade entry and no levels (T-0216).
    ///
    /// @return `true` if the levels of [#depth] are written
    default boolean includesBook() {
        return true;
    }
}
