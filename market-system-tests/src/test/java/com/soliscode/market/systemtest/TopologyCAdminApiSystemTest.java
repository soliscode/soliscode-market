package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.session.RiskConfig;
import com.soliscode.market.session.RiskConfigReloader;
import com.soliscode.market.test.TopologyCAdminRelaySystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code AdminApiSystemTest} (Feature 021).
///
/// Beans are retrieved from the primary context rather than {@code @Autowired}.
/// Extends {@link TopologyCAdminRelaySystemTest} (WebApplicationType.SERVLET
/// with admin REST profile) so the admin HTTP server is reachable, even though
/// this test drives the service layer directly without HTTP calls.
@Tag("system")
class TopologyCAdminApiSystemTest extends TopologyCAdminRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int FIRM_ID = 1;

    private static MembershipService membershipService() {
        return primaryContext().getBean(MembershipService.class);
    }

    private static RiskConfigReloader riskConfigReloader() {
        return primaryContext().getBean(RiskConfigReloader.class);
    }

    private static RiskConfig riskConfig() {
        return primaryContext().getBean(RiskConfig.class);
    }

    @AfterEach
    void unsuspendCleanup() throws Exception {
        membershipService().resumeFirm(FIRM_ID, Principal.SYSTEM, "test cleanup")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void suspendParticipant_blocksFurtherOrders() throws Exception {
        String restingId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        Message restAck = orderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(getCharField(restAck, 150))
                .as("ExecType (tag 150) before suspension")
                .isEqualTo('0');

        membershipService().suspendFirm(FIRM_ID, Principal.SYSTEM, "test")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

        String rejectedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build());
        Message rejected = orderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType (tag 150) for NEW order while participant suspended")
                .isEqualTo('8');
        assertThat(stringField(rejected, 58))
                .as("Tag 58 (Text) for participant-suspension rejection")
                .containsIgnoringCase("suspend");

        String cancelId = uniqueId();
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build());
        Message cancelResponse = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(getCharField(cancelResponse, 150))
                .as("ExecType (tag 150) for cancel while suspended")
                .isEqualTo('4');
    }

    @Test
    void unsuspendParticipant_restoresOrderEntry() throws Exception {
        membershipService().suspendFirm(FIRM_ID, Principal.SYSTEM, "test")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

        String suspendedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(suspendedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        Message rejected = orderEntryClient.awaitExecReport(suspendedId, TIMEOUT);
        assertThat(getCharField(rejected, 150))
                .as("ExecType (tag 150) while suspended")
                .isEqualTo('8');

        membershipService().resumeFirm(FIRM_ID, Principal.SYSTEM, "test")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

        String acceptedId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        Message ack = orderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("ExecType (tag 150) after unsuspend")
                .isEqualTo('0');
    }

    @Test
    void admin_runtimeConfigReload_appliesNewLimits() {
        RiskConfig original = riskConfig();
        try {
            String preReloadId = uniqueId();
            orderEntryClient.send(NewOrderSingleBuilder.create()
                    .clOrdId(preReloadId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("99").build());
            Message preAck = orderEntryClient.awaitExecReport(preReloadId, TIMEOUT);
            assertThat(preAck).isNotNull();
            assertThat(stringField(preAck, 39))
                    .as("pre-reload order should be accepted (OrdStatus=0 New)")
                    .isEqualTo("0");

            orderEntryClient.send(OrderCancelRequestBuilder.create()
                    .clOrdId(uniqueId()).origClOrdId(preReloadId).symbol("AAPL")
                    .side('1').build());

            RiskConfig tighter = new RiskConfig(
                    original.maxNetLongPosition(),
                    original.maxNetShortPosition(),
                    original.maxGrossPosition(),
                    original.maxDailyQty(),
                    original.maxDailyNotional(),
                    original.maxOpenExposure(),
                    original.maxFirmOpenExposure(),
                    1_000_000L);
            riskConfigReloader().reload(tighter);

            String postReloadId = uniqueId();
            orderEntryClient.send(NewOrderSingleBuilder.create()
                    .clOrdId(postReloadId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("99").build());
            Message postReport = orderEntryClient.awaitExecReport(postReloadId, TIMEOUT);
            assertThat(postReport).isNotNull();
            assertThat(stringField(postReport, 39))
                    .as("post-reload order should be rejected (OrdStatus=8) under "
                            + "tighter max-order-notional limit")
                    .isEqualTo("8");
            assertThat(stringField(postReport, 58))
                    .as("rejection Text should reference the notional limit")
                    .contains("notional");
        } finally {
            riskConfigReloader().reload(original);
        }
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
