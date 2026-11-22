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
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// Self-match prevention (SMP) scenarios on Topology B (Chronicle Queue, persistence enabled).
///
/// Mirrors `SelfMatchPreventionSystemTest` to verify that account-ID encoding
/// survives SBE serialization and the CANCEL_BOTH SMP mode fires correctly
/// through the Chronicle Queue transport.
///
/// Topology B has `self-match-prevention: CANCEL_BOTH` and `key: ACCOUNT`
/// in `application-topology-b.yml`, matching the Topology A configuration.
///
/// T-0131 — transport migrated to Artio. Multi-session tests use
/// `ARTIOTBCLIENT2` / `ARTIOTBCLIENT3` via `additionalArtioOrderEntryClient`.
@Tag("system")
class TopologyBSmpSystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private InMemoryMembershipService membershipService;

    private ArtioFixTestClient client2;
    private ArtioFixTestClient client3;

    @BeforeEach
    void registerAccountsAndClients() throws Exception {
        ensureFirmAndAccounts();
        client2 = additionalArtioOrderEntryClient("ARTIOTBCLIENT2");
        client3 = additionalArtioOrderEntryClient("ARTIOTBCLIENT3");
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
        if (membershipService.findFirm(901).isEmpty()) {
            membershipService.createFirm(
                    new NewFirmRequest(901, "smp-test-firm-b", false),
                    Principal.SYSTEM, "TB SMP test setup").get();
        }
        ensureAccount(9001, "SMP_ACME");
        ensureAccount(9002, "SMP_DESK1");
        ensureAccount(9003, "SMP_DESK2");
        ensureAccount(9004, "SMP_OTHER");
    }

    private void ensureAccount(final int id, final String tag) throws Exception {
        if (membershipService.findAccount(id).isEmpty()) {
            membershipService.createAccount(
                    NewAccountRequest.of(id, 901, tag),
                    Principal.SYSTEM, "TB SMP test setup").get();
        }
    }

    private static Encoder limit(final String clOrdId, final char side, final String qty,
                                 final String price, final String account) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side(side)
                .orderType('2').quantity(qty).price(price)
                .account(account)
                .build();
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
