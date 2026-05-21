package com.soliscode.market.admin.fix;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.MassActionRejectReason;
import quickfix.field.MassActionResponse;
import quickfix.field.MassActionScope;
import quickfix.field.MassActionType;
import quickfix.field.MsgType;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.field.TransactTime;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class OrderMassActionReportBuilderTest {

    private final OrderMassActionReportBuilder builder = new OrderMassActionReportBuilder();

    @Test
    void buildAck_setsMsgType_andEchoesActionTypeScopeClOrdId() throws Exception {
        Message ack = builder.buildAck("CL-CA-1", '3', 7,
                OrderMassActionReportBuilder.RESPONSE_COMPLETED, /* symbol */ null);

        assertThat(ack.getHeader().getString(MsgType.FIELD)).isEqualTo("BZ");
        assertThat(ack.getString(ClOrdID.FIELD)).isEqualTo("CL-CA-1");
        assertThat(ack.getChar(MassActionType.FIELD)).isEqualTo('3');
        assertThat(ack.getInt(MassActionScope.FIELD)).isEqualTo(7);
        assertThat(ack.getChar(MassActionResponse.FIELD)).isEqualTo('2');
        assertThat(ack.isSetField(TransactTime.FIELD)).isTrue();
    }

    @Test
    void buildAck_acceptedResponse_omitsRejectReason() throws Exception {
        Message ack = builder.buildAck("CL-CA-2", '1', 7,
                OrderMassActionReportBuilder.RESPONSE_ACCEPTED, "AAPL");
        assertThat(ack.getChar(MassActionResponse.FIELD)).isEqualTo('1');
        assertThat(ack.isSetField(MassActionRejectReason.FIELD)).isFalse();
        assertThat(ack.getString(Symbol.FIELD)).isEqualTo("AAPL");
    }

    @Test
    void buildReject_setsResponseRejected_andRejectReasonAndText() throws Exception {
        Message reject = builder.buildReject("CL-CA-3", '5', 7,
                OrderMassActionReportBuilder.REJECT_NOT_SUPPORTED,
                "MassActionType=5 not supported", null);

        assertThat(reject.getChar(MassActionResponse.FIELD)).isEqualTo('0');
        assertThat(reject.getInt(MassActionRejectReason.FIELD)).isEqualTo(0);
        assertThat(reject.getString(Text.FIELD)).isEqualTo("MassActionType=5 not supported");
        assertThat(reject.getChar(MassActionType.FIELD)).isEqualTo('5');
        assertThat(reject.getInt(MassActionScope.FIELD)).isEqualTo(7);
        assertThat(reject.isSetField(Symbol.FIELD)).isFalse();
    }

    @Test
    void buildReject_otherReason_setsCode99() throws Exception {
        Message reject = builder.buildReject("CL-CA-4", '3', 7,
                OrderMassActionReportBuilder.REJECT_OTHER,
                "Internal error", null);
        assertThat(reject.getInt(MassActionRejectReason.FIELD)).isEqualTo(99);
    }

    @Test
    void buildReject_invalidOrUnknownSecurity_setsCode1() throws Exception {
        Message reject = builder.buildReject("CL-CA-5", '3', 1,
                OrderMassActionReportBuilder.REJECT_INVALID_OR_UNKNOWN_SEC,
                "Unknown symbol: XYZZY", "XYZZY");
        assertThat(reject.getInt(MassActionRejectReason.FIELD)).isEqualTo(1);
        assertThat(reject.getString(Symbol.FIELD)).isEqualTo("XYZZY");
    }

    @Test
    void buildReject_insufficientPermissions_setsCode4() throws Exception {
        Message reject = builder.buildReject("CL-CA-6", '3', 7,
                OrderMassActionReportBuilder.REJECT_INSUFFICIENT_PERMISSIONS,
                "Session not authorised", null);
        assertThat(reject.getInt(MassActionRejectReason.FIELD)).isEqualTo(4);
    }
}
