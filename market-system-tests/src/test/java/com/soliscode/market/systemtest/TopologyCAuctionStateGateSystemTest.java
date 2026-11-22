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

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code AuctionStateGateSystemTest} (Phase D.1).
///
/// Admin commands are routed via the bean from the primary context rather
/// than {@code @Autowired} (not available in the topology-C harness).
///
/// T-0131 — transport migrated to Artio.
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
    @DisplayName("opening auction collecting phase accepts limit orders")
    void openingAuctionCollectingPhaseAcceptsLimitOrders() {
        // An auction call is entered from a halt ("resume via auction"): CONTINUOUS does not lead
        // to OPENING_AUCTION, and the matching layer refuses a transition its table does not have
        // (T-0244). Before, this test resumed-into-auction an instrument that was trading, which
        // only ever half-worked.
        assertThat(adminCommandRouter().route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.HALT_INSTRUMENT.wireValue())
                        .withInstrumentId(AAPL_INSTRUMENT_ID)
                        .withCorrelationId(7L),
                "test-operator").status())
                .as("halt response status")
                .isEqualTo(AdminResponseStatus.OK.wireValue());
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
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        FixView ack = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(execType(ack))
                .as("ExecType during OPENING_AUCTION collecting phase")
                .isEqualTo('0');
    }

    @Test
    @DisplayName("suspend instrument rejects all new orders")
    void suspendInstrumentRejectsAllNewOrders() {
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
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("90").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(execType(rejected))
                .as("ExecType while suspended")
                .isEqualTo('8');
        assertThat(stringField(rejected, FixTags.TEXT))
                .as("rejection text should mention SUSPENDED state")
                .containsIgnoringCase("SUSPENDED");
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
