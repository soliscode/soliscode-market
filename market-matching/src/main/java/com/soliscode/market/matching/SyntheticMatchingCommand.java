/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.api.MatchingCommand;

/// A mutable `MatchingCommand` used for synthetic stop-trigger commands within
/// the matching layer. Pre-allocated once per `InstrumentProcessor`; reset before each use.
///
/// The concrete implementation (`MutableMatchingCommand`) lives in
/// `market-transport` and is injected by `market-app`. This interface
/// allows `InstrumentProcessor` to populate the command without importing
/// `market-transport` classes directly.
///
/// Thread safety: NOT thread-safe. Single-threaded use by owning `InstrumentProcessor`.
public interface SyntheticMatchingCommand extends MatchingCommand {

    /// Sets the command type.
    ///
    /// @param v the command type
    /// @return this command for chaining
    SyntheticMatchingCommand commandType(int v);

    /// Sets the session ID.
    ///
    /// @param v the session ID
    /// @return this command for chaining
    SyntheticMatchingCommand sessionId(int v);

    /// Sets the instrument ID.
    ///
    /// @param v the instrument ID
    /// @return this command for chaining
    SyntheticMatchingCommand instrumentId(int v);

    /// Sets the order ID.
    ///
    /// @param v the order ID
    /// @return this command for chaining
    SyntheticMatchingCommand orderId(long v);

    /// Sets the side.
    ///
    /// @param v the side wire value
    /// @return this command for chaining
    SyntheticMatchingCommand side(int v);

    /// Sets the order type.
    ///
    /// @param v the order type wire value
    /// @return this command for chaining
    SyntheticMatchingCommand orderType(int v);

    /// Sets the account ID.
    ///
    /// @param v the account ID
    /// @return this command for chaining
    SyntheticMatchingCommand accountId(int v);

    /// Sets the firm ID.
    ///
    /// @param v the firm ID
    /// @return this command for chaining
    SyntheticMatchingCommand firmId(int v);

    /// Sets the price.
    ///
    /// @param v the price (fixed-point x 10,000)
    /// @return this command for chaining
    SyntheticMatchingCommand price(long v);

    /// Sets the stop price.
    ///
    /// @param v the stop price (fixed-point x 10,000)
    /// @return this command for chaining
    SyntheticMatchingCommand stopPrice(long v);

    /// Sets the quantity.
    ///
    /// @param v the quantity
    /// @return this command for chaining
    SyntheticMatchingCommand quantity(long v);

    /// Sets the display quantity (iceberg clip).
    ///
    /// @param v the display quantity
    /// @return this command for chaining
    SyntheticMatchingCommand displayQuantity(long v);

    /// Sets the minimum fill quantity.
    ///
    /// @param v the minimum quantity
    /// @return this command for chaining
    SyntheticMatchingCommand minQuantity(long v);

    /// Sets the receipt timestamp.
    ///
    /// @param v the receipt timestamp in nanoseconds
    /// @return this command for chaining
    SyntheticMatchingCommand receiptTimestampNs(long v);

    /// Sets the client order ID.
    ///
    /// @param v the client order ID
    /// @return this command for chaining
    SyntheticMatchingCommand clOrdId(String v);

    /// Resets all fields to zero / empty for reuse.
    void reset();
}
