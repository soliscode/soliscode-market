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

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.session.RiskConfig;
import com.soliscode.market.session.RiskConfigReloader;
import com.soliscode.market.test.TopologyCAdminRelaySystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code AdminApiSystemTest} (Feature 021).
///
/// Beans are retrieved from the primary context rather than {@code @Autowired}.
/// Extends {@link TopologyCAdminRelaySystemTest} (WebApplicationType.SERVLET
/// with admin REST profile) so the admin HTTP server is reachable, even though
/// this test drives the service layer directly without HTTP calls.
///
/// T-0131 — transport migrated to Artio. The admin-REST base
/// `TopologyCAdminRelaySystemTest` inherits the Artio sibling clients from
/// `TopologyCRelaySystemTest`, so no base-class changes are needed.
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
    @DisplayName("suspend participant blocks further orders")
    void suspendParticipantBlocksFurtherOrders() throws Exception {
        String restingId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        FixView restAck = artioOrderEntryClient.awaitExecReport(restingId, TIMEOUT);
        assertThat(execType(restAck))
                .as("ExecType (tag 150) before suspension")
                .isEqualTo('0');

        membershipService().suspendFirm(FIRM_ID, Principal.SYSTEM, "test")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

        String rejectedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(rejectedId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(rejectedId, TIMEOUT);
        assertThat(execType(rejected))
                .as("ExecType (tag 150) for NEW order while participant suspended")
                .isEqualTo('8');
        assertThat(stringField(rejected, FixTags.TEXT))
                .as("Tag 58 (Text) for participant-suspension rejection")
                .containsIgnoringCase("suspend");

        String cancelId = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(restingId).symbol("AAPL")
                .side('1').build());
        FixView cancelResponse = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(execType(cancelResponse))
                .as("ExecType (tag 150) for cancel while suspended")
                .isEqualTo('4');
    }

    @Test
    @DisplayName("unsuspend participant restores order entry")
    void unsuspendParticipantRestoresOrderEntry() throws Exception {
        membershipService().suspendFirm(FIRM_ID, Principal.SYSTEM, "test")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

        String suspendedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(suspendedId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("85").build());
        FixView rejected = artioOrderEntryClient.awaitExecReport(suspendedId, TIMEOUT);
        assertThat(execType(rejected))
                .as("ExecType (tag 150) while suspended")
                .isEqualTo('8');

        membershipService().resumeFirm(FIRM_ID, Principal.SYSTEM, "test")
                .get(5, java.util.concurrent.TimeUnit.SECONDS);

        String acceptedId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(acceptedId).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        FixView ack = artioOrderEntryClient.awaitExecReport(acceptedId, TIMEOUT);
        assertThat(execType(ack))
                .as("ExecType (tag 150) after unsuspend")
                .isEqualTo('0');
    }

    @Test
    @DisplayName("admin runtime config reload applies new limits")
    void adminRuntimeConfigReloadAppliesNewLimits() {
        RiskConfig original = riskConfig();
        try {
            String preReloadId = uniqueId();
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(preReloadId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("99").build());
            FixView preAck = artioOrderEntryClient.awaitExecReport(preReloadId, TIMEOUT);
            assertThat(preAck).isNotNull();
            assertThat(stringField(preAck, FixTags.ORD_STATUS))
                    .as("pre-reload order should be accepted (OrdStatus=0 New)")
                    .isEqualTo("0");

            artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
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
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(postReloadId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("99").build());
            FixView postReport = artioOrderEntryClient.awaitExecReport(postReloadId, TIMEOUT);
            assertThat(postReport).isNotNull();
            assertThat(stringField(postReport, FixTags.ORD_STATUS))
                    .as("post-reload order should be rejected (OrdStatus=8) under "
                            + "tighter max-order-notional limit")
                    .isEqualTo("8");
            assertThat(stringField(postReport, FixTags.TEXT))
                    .as("rejection Text should reference the notional limit")
                    .contains("notional");
        } finally {
            riskConfigReloader().reload(original);
        }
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
