/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code AdminHaltResumeSystemTest} (Feature 021, AC-AD-03 / AC-AD-04).
///
/// Admin commands are routed via the bean from the primary context rather
/// than {@code @Autowired} (not available in the topology-C harness).
///
/// T-0131 — transport migrated to Artio.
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
    @DisplayName("admin halt instrument blocks further orders")
    void adminHaltInstrumentBlocksFurtherOrders() {
        String restingId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        FixView restAck = artioOrderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(execType(restAck))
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
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(execType(rejected))
                .as("ExecType while halted")
                .isEqualTo('8');
        assertThat(stringField(rejected, FixTags.TEXT))
                .as("rejection text should mention trading state")
                .containsIgnoringCase("not available");

        String cancelId = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build());
        FixView cancelAck = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(execType(cancelAck))
                .as("ExecType for cancel while halted")
                .isEqualTo('4');
    }

    @Test
    @DisplayName("admin resume instrument restores order entry")
    void adminResumeInstrumentRestoresOrderEntry() {
        adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(2L),
                "test-operator");

        String haltedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(haltedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        FixView haltedMsg = artioOrderEntryClient.awaitExecReport(haltedId, TIMEOUT);
        assertThat(execType(haltedMsg))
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
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        FixView ack = artioOrderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(execType(ack))
                .as("ExecType after resume")
                .isEqualTo('0');
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char execType(final FixView view) {
        if (!view.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType (tag 150) not set on " + view);
        }
        return view.getString(FixTags.EXEC_TYPE).charAt(0);
    }

    private static String stringField(final FixView view, final int tag) {
        return view.isSetField(tag) ? view.getString(tag) : "";
    }
}
