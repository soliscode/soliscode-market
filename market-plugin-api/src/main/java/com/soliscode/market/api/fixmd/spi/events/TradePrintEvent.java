/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi.events;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.InstrumentReference;

/// Read-only view handed to
/// [com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin#encodeTradePrintBody]
/// for each public trade print.
public interface TradePrintEvent {

    /// Returns the instrument identifier this trade covers.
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

    /// Returns the venue trade identifier. Historically named and used as a `RptSeq`; it is
    /// **not** the book's sequence number, and since T-0215 the standard dialects do not write
    /// it into `RptSeq (83)`. Prefer [#tradeId()].
    ///
    /// @return the venue trade identifier
    long rptSeq();

    /// Returns the venue-unique trade identifier, which a dialect emits as the entry's
    /// identity (`MDEntryID (278)` in the standard FIX dialects), or `0` if there is none.
    ///
    /// @return the trade identifier, or `0`
    default long tradeId() {
        return rptSeq();
    }

    /// Returns the log incarnation of the trade of [#tradeId] (plugin API 4.0.0, T-0511): the
    /// trade's id is the two together, and the number alone can repeat after the matching shard's
    /// log is emptied or restored. A FIX dialect writes them as one text, the 22 characters of
    /// `VenueIds.tradeId`, the same text as on the trade's `ExecutionReport`s. 0 where the venue has
    /// no log incarnation (the number is then the id), and for an RFQ trade.
    ///
    /// @return the trade's log incarnation, or 0
    default long tradeIncarnation() {
        return 0L;
    }

    /// Returns the fill event whose public-print attributes (price, quantity,
    /// execution date) are emitted on the wire.
    ///
    /// @return the fill event
    FillEvent fill();

    /// Returns the trade price (fixed-point at `PriceScale.UNIT` (× 10⁹)). T-0116: primitive
    /// accessor so allocation-free flyweights can populate price + quantity
    /// without constructing a `FillEvent` record per event. The default
    /// delegates to [#fill()] for legacy implementers.
    ///
    /// @return the trade price
    default long price() {
        return fill().fillPrice();
    }

    /// Returns the trade quantity. T-0116: primitive accessor — see
    /// [#price()] for rationale.
    ///
    /// @return the trade quantity
    default long quantity() {
        return fill().fillQuantity();
    }

    /// T-0307 (Feature 011 Rule MD-1, ADR 049): the FIX tag of the field that marks an RFQ trade's
    /// print (`market.market-data.rfq-trade-mark.field`: MDMkt 275, TradingSessionSubID 625 or
    /// TradeCondition 277), written in the trade's entry with [#markValue]; `0` for none (an
    /// order-book trade, or the mark set to `NONE`).
    ///
    /// @return the tag, or `0`
    default int markTag() {
        return 0;
    }

    /// T-0307: the value of the mark ([#markTag]); empty when there is none.
    ///
    /// @return the value
    default CharSequence markValue() {
        return "";
    }

    /// Returns the event-emit time in nanoseconds since the Unix epoch.
    ///
    /// @return the sending-time timestamp
    long sendingTimeNanos();

    /// Returns the opaque plugin-local subscription state, or `null`.
    ///
    /// @return the per-subscription plugin state, or `null`
    @Nullable Object pluginLocalState();
}
