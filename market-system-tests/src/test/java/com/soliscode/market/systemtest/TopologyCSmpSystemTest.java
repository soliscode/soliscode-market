/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0015: Self-match prevention (SMP) scenarios on Topology C
/// (primary + relay split over Aeron IPC).
///
/// Mirrors `TopologyBSmpSystemTest`. Verifies that account-ID encoding
/// survives SBE serialization and the CANCEL_BOTH SMP mode fires
/// correctly through the Aeron-backed primary↔relay path.
///
/// `application-topology-c-primary.yml` declares
/// `self-match-prevention: CANCEL_BOTH`.
///
/// T-0131 — transport migrated to Artio. Account (tag 1) flows through
/// `ArtioNewOrderSingleBuilder.account(String)`.
@Tag("system")
class TopologyCSmpSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private ArtioFixTestClient client2;
    private ArtioFixTestClient client3;

    @BeforeEach
    void registerAccountsAndClients() throws Exception {
        ensureFirmAndAccounts();
        client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        client3 = additionalArtioOrderEntryClient("ARTIOCCLIENT3");
    }

    /// CANCEL_BOTH with same account: crossing orders from different sessions
    /// carrying the same Account tag are both cancelled.
    @Test
    @DisplayName("cancel both same account cancels both sides")
    void cancelBothSameAccountCancelsBothSides() {
        String sellId = uid();
        String buyId = uid();

        artioOrderEntryClient.send(limit(sellId, '2', "100", "100", "SMP_ACME"));
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        client2.send(limit(buyId, '1', "100", "100", "SMP_ACME"));

        assertThat(artioOrderEntryClient.awaitExecReportWithType(sellId, '4', TIMEOUT))
                .isCancelled().hasClOrdId(sellId);
        assertThat(client2.awaitExecReportWithType(buyId, '4', TIMEOUT))
                .isCancelled().hasClOrdId(buyId);
    }

    /// CANCEL_BOTH with different accounts: orders with distinct Account tags
    /// are not blocked by SMP and fill normally.
    @Test
    @DisplayName("cancel both different account fills normally")
    void cancelBothDifferentAccountFillsNormally() {
        String sellId = uid();
        String buyId = uid();

        artioOrderEntryClient.send(limit(sellId, '2', "100", "100", "SMP_DESK1"));
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        client2.send(limit(buyId, '1', "100", "100", "SMP_DESK2"));

        assertThat(client2.awaitExecReportWithType(buyId, 'F', TIMEOUT))
                .hasExecType('F').hasFillQty(new BigDecimal("100"));
        assertThat(artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT))
                .hasExecType('F').hasFillQty(new BigDecimal("100"));
    }

    /// Third-party resting liquidity at the same price is unaffected when SMP
    /// cancels the aggressor and its matching resting counterpart.
    @Test
    @DisplayName("cancel both third party resting liquidity untouched")
    void cancelBothThirdPartyRestingLiquidityUntouched() {
        String blockedSell = uid();
        String thirdPartySell = uid();
        String buyId = uid();

        artioOrderEntryClient.send(limit(blockedSell, '2', "50", "100", "SMP_ACME"));
        assertThat(artioOrderEntryClient.awaitExecReport(blockedSell, TIMEOUT)).isNew();

        client3.send(limit(thirdPartySell, '2', "50", "100", "SMP_OTHER"));
        assertThat(client3.awaitExecReport(thirdPartySell, TIMEOUT)).isNew();

        client2.send(limit(buyId, '1', "50", "100", "SMP_ACME"));

        assertThat(artioOrderEntryClient.awaitExecReportWithType(blockedSell, '4', TIMEOUT))
                .isCancelled();
        assertThat(client2.awaitExecReportWithType(buyId, '4', TIMEOUT))
                .isCancelled();

        java.util.List<FixView> thirdPartyMsgs = client3.capturedMessages().stream()
                .filter(m -> m.isSetField(FixTags.CL_ORD_ID)
                        && thirdPartySell.equals(m.getString(FixTags.CL_ORD_ID)))
                .toList();
        org.assertj.core.api.Assertions.assertThat(thirdPartyMsgs)
                .as("third-party order receives only New ack, no fill or cancel")
                .hasSize(1);
    }

    // -------------------------------------------------------------------------

    private void ensureFirmAndAccounts() throws Exception {
        InMemoryMembershipService membershipService = primaryContext()
                .getBean(InMemoryMembershipService.class);
        if (membershipService.findFirm(902).isEmpty()) {
            membershipService.createFirm(
                    new NewFirmRequest(902, "smp-test-firm-c", false),
                    Principal.SYSTEM, "TC SMP test setup").get();
        }
        ensureAccount(membershipService, 9101, "SMP_ACME");
        ensureAccount(membershipService, 9102, "SMP_DESK1");
        ensureAccount(membershipService, 9103, "SMP_DESK2");
        ensureAccount(membershipService, 9104, "SMP_OTHER");
    }

    private static void ensureAccount(final InMemoryMembershipService membershipService,
                                       final int id, final String tag) throws Exception {
        if (membershipService.findAccount(id).isEmpty()) {
            membershipService.createAccount(
                    NewAccountRequest.of(id, 902, tag),
                    Principal.SYSTEM, "TC SMP test setup").get();
        }
    }

    private static Encoder limit(final String clOrdId, final char side, final String qty,
                                 final String price, final String account) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("TSLA").side(side)
                .orderType('2').quantity(qty).price(price)
                .account(account)
                .build();
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
