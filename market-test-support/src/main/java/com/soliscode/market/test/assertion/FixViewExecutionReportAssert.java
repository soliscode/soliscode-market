/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.assertion;

import java.math.BigDecimal;

import org.assertj.core.api.AbstractAssert;

import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

/// AssertJ assertion extension for FIX 4.4 `ExecutionReport (35=8)` messages
/// captured via [FixView]. Mirrors the QFJ-side {@code ExecutionReportAssert}
/// (same chainable surface — `hasExecType`, `hasOrdStatus`, `hasClOrdId`,
/// `hasOrderId`, `hasFillPrice`, `hasFillQty`, `hasCumQty`, `hasLeavesQty`,
/// `hasOrdRejReason`, `hasSymbol`, `isNew`/`isPartialFill`/`isFill`/`isCancelled`/
/// `isRejected`, `hasNoFill`) but reads via `FixView.getXxx(tag)` and tag
/// constants from [FixTags] so no `QuickFIX/J *` imports are required. Part of
/// the T-0131 test-harness migration off `QuickFIX/J *`.
///
/// Field-presence semantics match the QFJ sibling: missing required tags fail
/// the assertion with a clear message via the [FixView#isSetField] guard.
public class FixViewExecutionReportAssert
        extends AbstractAssert<FixViewExecutionReportAssert, FixView> {

    /// Creates an assertion for the given captured ExecutionReport view.
    ///
    /// @param actual the FixView to assert on
    public FixViewExecutionReportAssert(final FixView actual) {
        super(actual, FixViewExecutionReportAssert.class);
    }

    /// Asserts that the `ExecType` (tag 150) matches the expected value.
    ///
    /// @param expected the expected `ExecType` character
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasExecType(final char expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.EXEC_TYPE)) {
            failWithMessage("ExecType (tag 150) not found in message");
        }
        char a = this.actual.getChar(FixTags.EXEC_TYPE);
        if (a != expected) {
            failWithMessage("Expected ExecType <%s> but was <%s>", expected, a);
        }
        return this;
    }

    /// Asserts that the `OrdStatus` (tag 39) matches the expected value.
    ///
    /// @param expected the expected `OrdStatus` character
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasOrdStatus(final char expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.ORD_STATUS)) {
            failWithMessage("OrdStatus (tag 39) not found in message");
        }
        char a = this.actual.getChar(FixTags.ORD_STATUS);
        if (a != expected) {
            failWithMessage("Expected OrdStatus <%s> but was <%s>", expected, a);
        }
        return this;
    }

    /// Asserts that the `ClOrdID` (tag 11) matches the expected value.
    ///
    /// @param expected the expected `ClOrdID` string
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasClOrdId(final String expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.CL_ORD_ID)) {
            failWithMessage("ClOrdID (tag 11) not found in message");
        }
        String a = this.actual.getString(FixTags.CL_ORD_ID);
        if (!expected.equals(a)) {
            failWithMessage("Expected ClOrdID <%s> but was <%s>", expected, a);
        }
        return this;
    }

    /// Asserts that the `OrderID` (tag 37) matches the expected value.
    ///
    /// @param expected the expected `OrderID` string
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasOrderId(final String expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.ORDER_ID)) {
            failWithMessage("OrderID (tag 37) not found in message");
        }
        String a = this.actual.getString(FixTags.ORDER_ID);
        if (!expected.equals(a)) {
            failWithMessage("Expected OrderID <%s> but was <%s>", expected, a);
        }
        return this;
    }

    /// Asserts that the `LastPx` (tag 31) matches the expected fill price.
    ///
    /// @param expected the expected fill price
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasFillPrice(final BigDecimal expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.LAST_PX)) {
            failWithMessage("LastPx (tag 31) not found in message");
        }
        double a = this.actual.getDouble(FixTags.LAST_PX);
        if (expected.compareTo(BigDecimal.valueOf(a)) != 0) {
            failWithMessage("Expected LastPx <%s> but was <%s>", expected, a);
        }
        return this;
    }

    /// Asserts that the `LastQty` (tag 32) matches the expected fill quantity.
    ///
    /// @param expected the expected fill quantity
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasFillQty(final BigDecimal expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.LAST_QTY)) {
            failWithMessage("LastQty (tag 32) not found in message");
        }
        double a = this.actual.getDouble(FixTags.LAST_QTY);
        if (expected.compareTo(BigDecimal.valueOf(a)) != 0) {
            failWithMessage("Expected LastQty <%s> but was <%s>", expected, a);
        }
        return this;
    }

    /// Asserts that the `CumQty` (tag 14) matches the expected value.
    ///
    /// @param expected the expected cumulative quantity
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasCumQty(final BigDecimal expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.CUM_QTY)) {
            failWithMessage("CumQty (tag 14) not found in message");
        }
        double a = this.actual.getDouble(FixTags.CUM_QTY);
        if (expected.compareTo(BigDecimal.valueOf(a)) != 0) {
            failWithMessage("Expected CumQty <%s> but was <%s>", expected, a);
        }
        return this;
    }

    /// Asserts that the `LeavesQty` (tag 151) matches the expected value.
    ///
    /// @param expected the expected leaves quantity
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasLeavesQty(final BigDecimal expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.LEAVES_QTY)) {
            failWithMessage("LeavesQty (tag 151) not found in message");
        }
        double a = this.actual.getDouble(FixTags.LEAVES_QTY);
        if (expected.compareTo(BigDecimal.valueOf(a)) != 0) {
            failWithMessage("Expected LeavesQty <%s> but was <%s>", expected, a);
        }
        return this;
    }

    /// Asserts that the `OrdRejReason` (tag 103) matches the expected value.
    ///
    /// @param expected the expected rejection reason code
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasOrdRejReason(final int expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.ORD_REJ_REASON)) {
            failWithMessage("OrdRejReason (tag 103) not found in message");
        }
        int a = this.actual.getInt(FixTags.ORD_REJ_REASON);
        if (a != expected) {
            failWithMessage("Expected OrdRejReason <%d> but was <%d>", expected, a);
        }
        return this;
    }

    /// Asserts that the `Text` (tag 58) matches the expected value.
    ///
    /// @param expected the expected text
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasText(final String expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.TEXT)) {
            failWithMessage("Text (tag 58) not found in message");
        }
        String a = this.actual.getString(FixTags.TEXT);
        if (!expected.equals(a)) {
            failWithMessage("Expected Text <%s> but was <%s>", expected, a);
        }
        return this;
    }

    /// Asserts that the `Symbol` (tag 55) matches the expected value.
    ///
    /// @param expected the expected symbol string
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasSymbol(final String expected) {
        isNotNull();
        if (!this.actual.isSetField(FixTags.SYMBOL)) {
            failWithMessage("Symbol (tag 55) not found in message");
        }
        String a = this.actual.getString(FixTags.SYMBOL);
        if (!expected.equals(a)) {
            failWithMessage("Expected Symbol <%s> but was <%s>", expected, a);
        }
        return this;
    }

    /// Asserts FIX 4.4 `ExecType=0` (New).
    ///
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert isNew() {
        return hasExecType('0');
    }

    /// Asserts FIX 4.4 `ExecType=F` (Trade) for a partial fill.
    ///
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert isPartialFill() {
        return hasExecType('F');
    }

    /// Asserts FIX 4.4 `ExecType=F` (Trade) for a full fill.
    ///
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert isFill() {
        return hasExecType('F');
    }

    /// Asserts FIX 4.4 `ExecType=4` (Cancelled).
    ///
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert isCancelled() {
        return hasExecType('4');
    }

    /// Asserts FIX 4.4 `ExecType=8` (Rejected).
    ///
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert isRejected() {
        return hasExecType('8');
    }

    /// Asserts that the message contains no fill (`LastQty` absent or zero).
    ///
    /// @return this assertion for chaining
    public FixViewExecutionReportAssert hasNoFill() {
        isNotNull();
        if (this.actual.isSetField(FixTags.LAST_QTY)) {
            double qty = this.actual.getDouble(FixTags.LAST_QTY);
            if (qty != 0.0) {
                failWithMessage("Expected no fill (LastQty=0) but was <%s>", qty);
            }
        }
        return this;
    }
}
