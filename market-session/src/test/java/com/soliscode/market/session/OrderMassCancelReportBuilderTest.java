package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.MassCancelRejectReason;
import quickfix.field.MassCancelRequestType;
import quickfix.field.MassCancelResponse;
import quickfix.field.MsgType;
import quickfix.field.OrderID;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.field.TotalAffectedOrders;
import quickfix.field.TransactTime;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class OrderMassCancelReportBuilderTest {

    private final OrderMassCancelReportBuilder builder = new OrderMassCancelReportBuilder();

    @Test
    void buildAck_perSecurity_setsExpectedFields() throws Exception {
        Message ack = builder.buildAck("CL-123",
                OrderMassCancelReportBuilder.RESPONSE_CANCEL_ORDERS_FOR_SECURITY,
                3, "AAPL");

        assertThat(ack.getHeader().getString(MsgType.FIELD)).isEqualTo("r");
        assertThat(ack.getString(ClOrdID.FIELD)).isEqualTo("CL-123");
        assertThat(ack.getString(OrderID.FIELD)).isEqualTo("NONE");
        assertThat(ack.getChar(MassCancelResponse.FIELD)).isEqualTo('1');
        assertThat(ack.getChar(MassCancelRequestType.FIELD)).isEqualTo('1');
        assertThat(ack.getInt(TotalAffectedOrders.FIELD)).isEqualTo(3);
        assertThat(ack.getString(Symbol.FIELD)).isEqualTo("AAPL");
        assertThat(ack.isSetField(TransactTime.FIELD)).isTrue();
    }

    @Test
    void buildAck_cancelAll_omitsSymbol() throws Exception {
        Message ack = builder.buildAck("CL-456",
                OrderMassCancelReportBuilder.RESPONSE_CANCEL_ALL_ORDERS,
                7, /* symbol */ null);

        assertThat(ack.getString(ClOrdID.FIELD)).isEqualTo("CL-456");
        assertThat(ack.getChar(MassCancelResponse.FIELD)).isEqualTo('7');
        assertThat(ack.getChar(MassCancelRequestType.FIELD)).isEqualTo('7');
        assertThat(ack.getInt(TotalAffectedOrders.FIELD)).isEqualTo(7);
        assertThat(ack.isSetField(Symbol.FIELD)).isFalse();
    }

    @Test
    void buildAck_zeroAffected_emitsTotalZero() throws Exception {
        Message ack = builder.buildAck("CL-789",
                OrderMassCancelReportBuilder.RESPONSE_CANCEL_ALL_ORDERS,
                0, null);
        assertThat(ack.getInt(TotalAffectedOrders.FIELD)).isEqualTo(0);
    }

    @Test
    void buildReject_setsResponseRejected_andRejectReasonAndText() throws Exception {
        Message reject = builder.buildReject("CL-999", '1',
                OrderMassCancelReportBuilder.REJECT_INVALID_OR_UNKNOWN_SEC,
                "Unknown symbol: XYZZY", "XYZZY");

        assertThat(reject.getChar(MassCancelResponse.FIELD)).isEqualTo('0');
        assertThat(reject.getChar(MassCancelRequestType.FIELD)).isEqualTo('1');
        assertThat(reject.getInt(MassCancelRejectReason.FIELD)).isEqualTo(1);
        assertThat(reject.getString(Text.FIELD)).isEqualTo("Unknown symbol: XYZZY");
        assertThat(reject.getString(Symbol.FIELD)).isEqualTo("XYZZY");
        assertThat(reject.getInt(TotalAffectedOrders.FIELD)).isEqualTo(0);
    }

    @Test
    void buildReject_unsupportedScope_emitsRejectReasonZero() throws Exception {
        Message reject = builder.buildReject("CL-AAA", '5',
                OrderMassCancelReportBuilder.REJECT_NOT_SUPPORTED,
                "Scope not supported", null);
        assertThat(reject.getInt(MassCancelRejectReason.FIELD)).isEqualTo(0);
        assertThat(reject.getChar(MassCancelRequestType.FIELD)).isEqualTo('5');
        assertThat(reject.isSetField(Symbol.FIELD)).isFalse();
    }

    @Test
    void buildReject_otherReason_setsCode99() throws Exception {
        Message reject = builder.buildReject("CL-BBB", '7',
                OrderMassCancelReportBuilder.REJECT_OTHER,
                "Mass cancel all-orders not configured", null);
        assertThat(reject.getInt(MassCancelRejectReason.FIELD)).isEqualTo(99);
    }
}
