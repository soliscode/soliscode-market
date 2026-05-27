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

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code AuctionStateGateSystemTest} (Phase D.1).
///
/// Admin commands are routed via the bean from the primary context rather
/// than {@code @Autowired} (not available in the topology-C harness).
@Tag("system")
class TopologyCAuctionStateGateSystemTest extends TopologyCRelaySystemTest {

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
    void openingAuction_collectingPhase_acceptsLimitOrders() {
        AdminResponse response = adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.RESUME_INSTRUMENT_AUCTION.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(1L),
                "test-operator");
        assertThat(response.status())
                .as("auction transition response status")
                .isEqualTo(AdminResponseStatus.OK.wireValue());

        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        Message ack = orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("ExecType during OPENING_AUCTION collecting phase")
                .isEqualTo('0');
    }

    @Test
    void suspendInstrument_rejectsAllNewOrders() {
        AdminResponse response = adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.SUSPEND_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(2L),
                "test-operator");
        assertThat(response.status())
                .as("suspend response status")
                .isEqualTo(AdminResponseStatus.OK.wireValue());

        String orderId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("90").build());
        Message rejected = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType while suspended")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("rejection text should mention SUSPENDED state")
                .containsIgnoringCase("SUSPENDED");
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
