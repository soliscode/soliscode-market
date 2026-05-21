package com.soliscode.market.test.assertion;

import java.math.BigDecimal;

import org.assertj.core.api.AbstractAssert;

import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.CumQty;
import quickfix.field.ExecType;
import quickfix.field.LastPx;
import quickfix.field.LastQty;
import quickfix.field.LeavesQty;
import quickfix.field.OrdRejReason;
import quickfix.field.OrdStatus;
import quickfix.field.OrderID;
import quickfix.field.Symbol;

/// AssertJ assertion extension for QuickFIX/J ExecutionReport (35=8) messages.
///
/// Provides type-safe, fluent assertions over raw QuickFIX/J `Message`
/// objects. All assertion methods return `this` for chaining.
public class ExecutionReportAssert extends AbstractAssert<ExecutionReportAssert, Message> {

    /// Creates an assertion for the given ExecutionReport message.
    ///
    /// @param actual the FIX message to assert on
    public ExecutionReportAssert(final Message actual) {
        super(actual, ExecutionReportAssert.class);
    }

    /// Asserts that the ExecType (tag 150) matches the expected value.
    ///
    /// @param expected the expected ExecType character
    /// @return this assertion for chaining
    public ExecutionReportAssert hasExecType(final char expected) {
        isNotNull();
        try {
            char actual = this.actual.getChar(ExecType.FIELD);
            if (actual != expected) {
                failWithMessage("Expected ExecType <%s> but was <%s>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("ExecType (tag 150) not found in message");
        }
        return this;
    }

    /// Asserts that the OrdStatus (tag 39) matches the expected value.
    ///
    /// @param expected the expected OrdStatus character
    /// @return this assertion for chaining
    public ExecutionReportAssert hasOrdStatus(final char expected) {
        isNotNull();
        try {
            char actual = this.actual.getChar(OrdStatus.FIELD);
            if (actual != expected) {
                failWithMessage("Expected OrdStatus <%s> but was <%s>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("OrdStatus (tag 39) not found in message");
        }
        return this;
    }

    /// Asserts that the ClOrdID (tag 11) matches the expected value.
    ///
    /// @param expected the expected ClOrdID string
    /// @return this assertion for chaining
    public ExecutionReportAssert hasClOrdId(final String expected) {
        isNotNull();
        try {
            String actual = this.actual.getString(ClOrdID.FIELD);
            if (!expected.equals(actual)) {
                failWithMessage("Expected ClOrdID <%s> but was <%s>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("ClOrdID (tag 11) not found in message");
        }
        return this;
    }

    /// Asserts that the OrderID (tag 37) matches the expected value.
    ///
    /// @param expected the expected OrderID string
    /// @return this assertion for chaining
    public ExecutionReportAssert hasOrderId(final String expected) {
        isNotNull();
        try {
            String actual = this.actual.getString(OrderID.FIELD);
            if (!expected.equals(actual)) {
                failWithMessage("Expected OrderID <%s> but was <%s>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("OrderID (tag 37) not found in message");
        }
        return this;
    }

    /// Asserts that the LastPx (tag 31) matches the expected fill price.
    ///
    /// @param expected the expected fill price
    /// @return this assertion for chaining
    public ExecutionReportAssert hasFillPrice(final BigDecimal expected) {
        isNotNull();
        try {
            double actual = this.actual.getDouble(LastPx.FIELD);
            if (expected.compareTo(BigDecimal.valueOf(actual)) != 0) {
                failWithMessage("Expected LastPx <%s> but was <%s>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("LastPx (tag 31) not found in message");
        }
        return this;
    }

    /// Asserts that the LastQty (tag 32) matches the expected fill quantity.
    ///
    /// @param expected the expected fill quantity
    /// @return this assertion for chaining
    public ExecutionReportAssert hasFillQty(final BigDecimal expected) {
        isNotNull();
        try {
            double actual = this.actual.getDouble(LastQty.FIELD);
            if (expected.compareTo(BigDecimal.valueOf(actual)) != 0) {
                failWithMessage("Expected LastQty <%s> but was <%s>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("LastQty (tag 32) not found in message");
        }
        return this;
    }

    /// Asserts that the CumQty (tag 14) matches the expected value.
    ///
    /// @param expected the expected cumulative quantity
    /// @return this assertion for chaining
    public ExecutionReportAssert hasCumQty(final BigDecimal expected) {
        isNotNull();
        try {
            double actual = this.actual.getDouble(CumQty.FIELD);
            if (expected.compareTo(BigDecimal.valueOf(actual)) != 0) {
                failWithMessage("Expected CumQty <%s> but was <%s>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("CumQty (tag 14) not found in message");
        }
        return this;
    }

    /// Asserts that the LeavesQty (tag 151) matches the expected value.
    ///
    /// @param expected the expected leaves quantity
    /// @return this assertion for chaining
    public ExecutionReportAssert hasLeavesQty(final BigDecimal expected) {
        isNotNull();
        try {
            double actual = this.actual.getDouble(LeavesQty.FIELD);
            if (expected.compareTo(BigDecimal.valueOf(actual)) != 0) {
                failWithMessage("Expected LeavesQty <%s> but was <%s>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("LeavesQty (tag 151) not found in message");
        }
        return this;
    }

    /// Asserts that the OrdRejReason (tag 103) matches the expected value.
    ///
    /// @param expected the expected rejection reason code
    /// @return this assertion for chaining
    public ExecutionReportAssert hasOrdRejReason(final int expected) {
        isNotNull();
        try {
            int actual = this.actual.getInt(OrdRejReason.FIELD);
            if (actual != expected) {
                failWithMessage("Expected OrdRejReason <%d> but was <%d>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("OrdRejReason (tag 103) not found in message");
        }
        return this;
    }

    /// Asserts that the Symbol (tag 55) matches the expected value.
    ///
    /// @param expected the expected symbol string
    /// @return this assertion for chaining
    public ExecutionReportAssert hasSymbol(final String expected) {
        isNotNull();
        try {
            String actual = this.actual.getString(Symbol.FIELD);
            if (!expected.equals(actual)) {
                failWithMessage("Expected Symbol <%s> but was <%s>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("Symbol (tag 55) not found in message");
        }
        return this;
    }

    /// Asserts FIX 4.4 ExecType=0 (New).
    ///
    /// @return this assertion for chaining
    public ExecutionReportAssert isNew() {
        return hasExecType('0');
    }

    /// Asserts FIX 4.4 ExecType=F (Trade) for a partial fill.
    ///
    /// @return this assertion for chaining
    public ExecutionReportAssert isPartialFill() {
        return hasExecType('F');
    }

    /// Asserts FIX 4.4 ExecType=F (Trade) for a full fill.
    ///
    /// @return this assertion for chaining
    public ExecutionReportAssert isFill() {
        return hasExecType('F');
    }

    /// Asserts FIX 4.4 ExecType=4 (Cancelled).
    ///
    /// @return this assertion for chaining
    public ExecutionReportAssert isCancelled() {
        return hasExecType('4');
    }

    /// Asserts FIX 4.4 ExecType=8 (Rejected).
    ///
    /// @return this assertion for chaining
    public ExecutionReportAssert isRejected() {
        return hasExecType('8');
    }

    /// Asserts that the message contains no fill (LastQty absent or zero).
    ///
    /// @return this assertion for chaining
    public ExecutionReportAssert hasNoFill() {
        isNotNull();
        try {
            if (actual.isSetField(LastQty.FIELD)) {
                double qty = actual.getDouble(LastQty.FIELD);
                if (qty != 0.0) {
                    failWithMessage("Expected no fill (LastQty=0) but was <%s>", qty);
                }
            }
        } catch (FieldNotFound ignored) {
            // LastQty absent is acceptable for hasNoFill
        }
        return this;
    }
}
