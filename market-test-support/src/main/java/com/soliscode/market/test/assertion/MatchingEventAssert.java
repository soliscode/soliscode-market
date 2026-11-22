/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.assertion;

import org.assertj.core.api.AbstractAssert;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;

/// AssertJ assertion extension for `MatchingEvent` domain objects.
///
/// Used in white-box integration tests where events are captured directly
/// from the matching layer (e.g. via `CapturingTransport` or
/// `InProcessMatchingDriver`).
public class MatchingEventAssert extends AbstractAssert<MatchingEventAssert, MatchingEvent> {

    /// Creates an assertion for the given matching event.
    ///
    /// @param actual the matching event to assert on
    public MatchingEventAssert(final MatchingEvent actual) {
        super(actual, MatchingEventAssert.class);
    }

    /// Asserts that the exec type matches the expected value.
    ///
    /// @param expected the expected exec type
    /// @return this assertion for chaining
    public MatchingEventAssert hasExecType(final ExecType expected) {
        isNotNull();
        int wire = actual.execType();
        if (wire != expected.wireValue()) {
            failWithMessage("Expected execType <%s> (wire=%d) but was wire=%d",
                expected, expected.wireValue(), wire);
        }
        return this;
    }

    /// Asserts that the order ID matches the expected value.
    ///
    /// @param expected the expected order ID
    /// @return this assertion for chaining
    public MatchingEventAssert hasOrderId(final long expected) {
        isNotNull();
        if (actual.orderId() != expected) {
            failWithMessage("Expected orderId <%d> but was <%d>", expected, actual.orderId());
        }
        return this;
    }

    /// Asserts that the fill price matches the expected value.
    ///
    /// @param expected the expected fill price
    /// @return this assertion for chaining
    public MatchingEventAssert hasFillPrice(final long expected) {
        isNotNull();
        if (actual.fillPrice() != expected) {
            failWithMessage("Expected fillPrice <%d> but was <%d>", expected, actual.fillPrice());
        }
        return this;
    }

    /// Asserts that the fill quantity matches the expected value.
    ///
    /// @param expected the expected fill quantity
    /// @return this assertion for chaining
    public MatchingEventAssert hasFillQuantity(final long expected) {
        isNotNull();
        if (actual.fillQuantity() != expected) {
            failWithMessage("Expected fillQuantity <%d> but was <%d>",
                expected, actual.fillQuantity());
        }
        return this;
    }

    /// Asserts that the leaves quantity matches the expected value.
    ///
    /// @param expected the expected leaves quantity
    /// @return this assertion for chaining
    public MatchingEventAssert hasLeavesQuantity(final long expected) {
        isNotNull();
        if (actual.leavesQuantity() != expected) {
            failWithMessage("Expected leavesQuantity <%d> but was <%d>",
                expected, actual.leavesQuantity());
        }
        return this;
    }

    /// Asserts that the cumulative quantity matches the expected value.
    ///
    /// @param expected the expected cumulative quantity
    /// @return this assertion for chaining
    public MatchingEventAssert hasCumulativeQuantity(final long expected) {
        isNotNull();
        if (actual.cumulativeQuantity() != expected) {
            failWithMessage("Expected cumulativeQuantity <%d> but was <%d>",
                expected, actual.cumulativeQuantity());
        }
        return this;
    }

    /// Asserts ExecType is FILL.
    ///
    /// @return this assertion for chaining
    public MatchingEventAssert isFill() {
        return hasExecType(ExecType.FILL);
    }

    /// Asserts ExecType is PARTIAL_FILL.
    ///
    /// @return this assertion for chaining
    public MatchingEventAssert isPartialFill() {
        return hasExecType(ExecType.PARTIAL_FILL);
    }

    /// Asserts ExecType is NEW.
    ///
    /// @return this assertion for chaining
    public MatchingEventAssert isNew() {
        return hasExecType(ExecType.NEW);
    }

    /// Asserts ExecType is CANCELLED.
    ///
    /// @return this assertion for chaining
    public MatchingEventAssert isCancelled() {
        return hasExecType(ExecType.CANCELLED);
    }

    /// Asserts ExecType is REJECTED.
    ///
    /// @return this assertion for chaining
    public MatchingEventAssert isRejected() {
        return hasExecType(ExecType.REJECTED);
    }
}
