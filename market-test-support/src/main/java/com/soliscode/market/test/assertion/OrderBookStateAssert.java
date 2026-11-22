/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.assertion;

import org.assertj.core.api.AbstractAssert;

import com.soliscode.market.test.driver.InProcessMatchingDriver;

/// AssertJ assertion extension for order book state via `InProcessMatchingDriver`.
///
/// Provides fluent assertions over order book depth, stop list size, and pool
/// state. Used in white-box integration tests.
public class OrderBookStateAssert extends AbstractAssert<OrderBookStateAssert, InProcessMatchingDriver> {

    private final int instrumentId;

    /// Creates an assertion for order book state of the given instrument.
    ///
    /// @param actual the in-process matching driver
    /// @param instrumentIdArg the instrument identifier
    public OrderBookStateAssert(final InProcessMatchingDriver actual, final int instrumentIdArg) {
        super(actual, OrderBookStateAssert.class);
        this.instrumentId = instrumentIdArg;
    }

    /// Asserts that the bid depth matches the expected value.
    ///
    /// @param expected the expected number of bid price levels
    /// @return this assertion for chaining
    public OrderBookStateAssert hasBidDepth(final int expected) {
        isNotNull();
        int depth = actual.bidDepth(instrumentId);
        if (depth != expected) {
            failWithMessage("Expected bid depth <%d> for instrument %d but was <%d>",
                expected, instrumentId, depth);
        }
        return this;
    }

    /// Asserts that the ask depth matches the expected value.
    ///
    /// @param expected the expected number of ask price levels
    /// @return this assertion for chaining
    public OrderBookStateAssert hasAskDepth(final int expected) {
        isNotNull();
        int depth = actual.askDepth(instrumentId);
        if (depth != expected) {
            failWithMessage("Expected ask depth <%d> for instrument %d but was <%d>",
                expected, instrumentId, depth);
        }
        return this;
    }

    /// Asserts that the total resting order count matches the expected value.
    ///
    /// @param expected the expected total resting order count
    /// @return this assertion for chaining
    public OrderBookStateAssert hasOrderCount(final int expected) {
        isNotNull();
        int count = actual.orderCount(instrumentId);
        if (count != expected) {
            failWithMessage("Expected order count <%d> for instrument %d but was <%d>",
                expected, instrumentId, count);
        }
        return this;
    }

    /// Asserts that the stop list size matches the expected value.
    ///
    /// @param expected the expected number of stop orders
    /// @return this assertion for chaining
    public OrderBookStateAssert hasStopListSize(final int expected) {
        isNotNull();
        int size = actual.stopListSize(instrumentId);
        if (size != expected) {
            failWithMessage("Expected stop list size <%d> for instrument %d but was <%d>",
                expected, instrumentId, size);
        }
        return this;
    }

    /// Asserts that the order book is not crossed (best bid strictly less than best ask).
    ///
    /// @return this assertion for chaining
    public OrderBookStateAssert hasNoCrossedBook() {
        isNotNull();
        actual.assertNoCrossedBook(instrumentId);
        return this;
    }
}
