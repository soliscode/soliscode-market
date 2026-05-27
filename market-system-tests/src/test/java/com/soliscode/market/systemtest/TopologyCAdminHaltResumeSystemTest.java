package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code AdminHaltResumeSystemTest} (Feature 021, AC-AD-03 / AC-AD-04).
///
/// Admin commands are routed via the bean from the primary context rather
/// than {@code @Autowired} (not available in the topology-C harness).
@Tag("system")
class TopologyCAdminHaltResumeSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL_INSTRUMENT_ID = 1;

    private static AdminCommandRouter adminCommandRouter() {
        return primaryContext().getBean(AdminCommandRouter.class);
    }

    @AfterEach
    void resumeInstrument() {
        adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.RESUME_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(0L),
                "test-cleanup");
    }

    @Test
    void admin_haltInstrument_blocksFurtherOrders() {
        String restingId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        Message restAck = orderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(getCharField(restAck, 150))
                .as("ExecType before halt")
                .isEqualTo('0');

        AdminResponse haltResponse = adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(1L),
                "test-operator");
        assertThat(haltResponse.status())
                .as("halt response status")
                .isEqualTo(AdminResponseStatus.OK.wireValue());

        String rejectedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build());
        Message rejected = orderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType while halted")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("rejection text should mention trading state")
                .containsIgnoringCase("not available");

        String cancelId = uniqueId();
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build());
        Message cancelAck = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(getCharField(cancelAck, 150))
                .as("ExecType for cancel while halted")
                .isEqualTo('4');
    }

    @Test
    void admin_resumeInstrument_restoresOrderEntry() {
        adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(2L),
                "test-operator");

        String haltedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(haltedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        Message haltedMsg = orderEntryClient.awaitExecReport(haltedId, TIMEOUT);
        assertThat(getCharField(haltedMsg, 150))
                .as("ExecType while halted")
                .isEqualTo('8');

        AdminResponse resumeResponse = adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.RESUME_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(3L),
                "test-operator");
        assertThat(resumeResponse.status())
                .as("resume response status")
                .isEqualTo(AdminResponseStatus.OK.wireValue());

        String acceptedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        Message ack = orderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("ExecType after resume")
                .isEqualTo('0');
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char getCharField(final Message msg, final int tag) {
        try {
            return msg.getChar(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found in " + msg, e);
        }
    }

    private static String stringField(final Message msg, final int tag) {
        try {
            return msg.getString(tag);
        } catch (quickfix.FieldNotFound e) {
            return "";
        }
    }
}
