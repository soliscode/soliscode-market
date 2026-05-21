package com.soliscode.market.test.assertion;

import java.math.BigDecimal;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests for `ExecutionReportAssert`: custom AssertJ assertion methods.
@Tag("unit")
class ExecutionReportAssertTest {

    private static Message execReport(final char execType, final char ordStatus) {
        Message msg = new Message();
        msg.setChar(ExecType.FIELD, execType);
        msg.setChar(OrdStatus.FIELD, ordStatus);
        return msg;
    }

    private static Message fullExecReport() {
        Message msg = new Message();
        msg.setChar(ExecType.FIELD, 'F');         // FIX 4.4 Trade
        msg.setChar(OrdStatus.FIELD, '2');         // Filled
        msg.setString(ClOrdID.FIELD, "CL-001");
        msg.setString(OrderID.FIELD, "ORD-001");
        msg.setString(Symbol.FIELD, "AAPL");
        msg.setDouble(LastPx.FIELD, 150.25);
        msg.setDouble(LastQty.FIELD, 100.0);
        msg.setDouble(CumQty.FIELD, 100.0);
        msg.setDouble(LeavesQty.FIELD, 0.0);
        return msg;
    }

    @Test
    void should_passForCorrectExecType() {
        Message msg = execReport('0', '0');
        new ExecutionReportAssert(msg).hasExecType('0');
    }

    @Test
    void should_failForWrongExecType() {
        Message msg = execReport('0', '0');
        assertThatThrownBy(() -> new ExecutionReportAssert(msg).hasExecType('2'))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ExecType");
    }

    @Test
    void should_passForCorrectOrdStatus() {
        Message msg = execReport('0', '0');
        new ExecutionReportAssert(msg).hasOrdStatus('0');
    }

    @Test
    void should_failForWrongOrdStatus() {
        Message msg = execReport('0', '0');
        assertThatThrownBy(() -> new ExecutionReportAssert(msg).hasOrdStatus('2'))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("OrdStatus");
    }

    @Test
    void should_passForCorrectClOrdId() {
        Message msg = fullExecReport();
        new ExecutionReportAssert(msg).hasClOrdId("CL-001");
    }

    @Test
    void should_failForWrongClOrdId() {
        Message msg = fullExecReport();
        assertThatThrownBy(() -> new ExecutionReportAssert(msg).hasClOrdId("WRONG"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ClOrdID");
    }

    @Test
    void should_passForCorrectOrderId() {
        Message msg = fullExecReport();
        new ExecutionReportAssert(msg).hasOrderId("ORD-001");
    }

    @Test
    void should_passForCorrectSymbol() {
        Message msg = fullExecReport();
        new ExecutionReportAssert(msg).hasSymbol("AAPL");
    }

    @Test
    void should_failForWrongSymbol() {
        Message msg = fullExecReport();
        assertThatThrownBy(() -> new ExecutionReportAssert(msg).hasSymbol("GOOG"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Symbol");
    }

    @Test
    void should_passForCorrectFillPrice() {
        Message msg = fullExecReport();
        new ExecutionReportAssert(msg).hasFillPrice(new BigDecimal("150.25"));
    }

    @Test
    void should_passForCorrectFillQty() {
        Message msg = fullExecReport();
        new ExecutionReportAssert(msg).hasFillQty(new BigDecimal("100.0"));
    }

    @Test
    void should_passForCorrectCumQty() {
        Message msg = fullExecReport();
        new ExecutionReportAssert(msg).hasCumQty(new BigDecimal("100.0"));
    }

    @Test
    void should_passForCorrectLeavesQty() {
        Message msg = fullExecReport();
        new ExecutionReportAssert(msg).hasLeavesQty(BigDecimal.ZERO);
    }

    @Test
    void should_passForOrdRejReason() {
        Message msg = new Message();
        msg.setInt(OrdRejReason.FIELD, 1);
        new ExecutionReportAssert(msg).hasOrdRejReason(1);
    }

    @Test
    void should_failForWrongOrdRejReason() {
        Message msg = new Message();
        msg.setInt(OrdRejReason.FIELD, 1);
        assertThatThrownBy(() -> new ExecutionReportAssert(msg).hasOrdRejReason(2))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("OrdRejReason");
    }

    @Test
    void should_passIsNew() {
        new ExecutionReportAssert(execReport('0', '0')).isNew();
    }

    @Test
    void should_passIsPartialFill() {
        new ExecutionReportAssert(execReport('F', '1')).isPartialFill();
    }

    @Test
    void should_passIsFill() {
        new ExecutionReportAssert(execReport('F', '2')).isFill();
    }

    @Test
    void should_passIsCancelled() {
        new ExecutionReportAssert(execReport('4', '4')).isCancelled();
    }

    @Test
    void should_passIsRejected() {
        new ExecutionReportAssert(execReport('8', '8')).isRejected();
    }

    @Test
    void should_passHasNoFill_whenLastQtyAbsent() {
        Message msg = execReport('0', '0');
        new ExecutionReportAssert(msg).hasNoFill();
    }

    @Test
    void should_passHasNoFill_whenLastQtyIsZero() {
        Message msg = execReport('0', '0');
        msg.setDouble(LastQty.FIELD, 0.0);
        new ExecutionReportAssert(msg).hasNoFill();
    }

    @Test
    void should_failHasNoFill_whenLastQtyIsNonZero() {
        Message msg = execReport('2', '2');
        msg.setDouble(LastQty.FIELD, 100.0);
        assertThatThrownBy(() -> new ExecutionReportAssert(msg).hasNoFill())
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("no fill");
    }

    @Test
    void should_supportFluentChaining() {
        Message msg = fullExecReport();
        // This should not throw — verifies chaining returns the same assert
        new ExecutionReportAssert(msg)
                .isFill()
                .hasClOrdId("CL-001")
                .hasOrderId("ORD-001")
                .hasSymbol("AAPL")
                .hasFillPrice(new BigDecimal("150.25"))
                .hasFillQty(new BigDecimal("100.0"))
                .hasCumQty(new BigDecimal("100.0"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    @Test
    void should_failOnMissingField() {
        Message msg = new Message(); // empty message
        assertThatThrownBy(() -> new ExecutionReportAssert(msg).hasExecType('0'))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("not found");
    }
}
