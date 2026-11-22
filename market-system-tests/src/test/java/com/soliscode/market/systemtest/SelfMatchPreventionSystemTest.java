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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for Self-Match Prevention at FIX wire level.
///
/// Covers AC-SMP-01 through AC-SMP-07 — see
/// `docs/system-design/features/030-self-match-prevention/requirements.md`.
///
/// The `topology-a` profile sets `self-match-prevention: CANCEL_BOTH`
/// with `key: ACCOUNT`. Other system tests are unaffected because they do not
/// set FIX tag 1 (Account), so `MembershipService.resolveAccountId(null) == 0`
/// and the SMP check requires a non-zero key on both sides. This test class
/// registers concrete account records in `@BeforeEach` so the orders it sends
/// carry non-zero `accountId`s.
///
/// All three SMP modes (CANCEL_RESTING, CANCEL_AGGRESSIVE, CANCEL_BOTH) and
/// both keys (ACCOUNT, FIRM) are exercised exhaustively at the unit level by
/// `ClobMatchingEngineSmpTest`. This class verifies the dominant
/// operational mode (CANCEL_BOTH / ACCOUNT) end-to-end through the FIX
/// session layer.
///
/// T-0131 wave-4 migration — uses the new `account(...)` builder method
/// on [ArtioNewOrderSingleBuilder] to set FIX tag 1.
class SelfMatchPreventionSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private InMemoryMembershipService membershipService;

    private ArtioFixTestClient client2;
    private ArtioFixTestClient client3;

    @BeforeEach
    void registerAccountsAndExtraClients() throws Exception {
        // Pre-register the test account entities used by the SMP scenarios so
        // the FIX translator resolves them to non-zero ids.
        // MembershipService.resolveAccountId() returns 0 for unknown tags,
        // which would defeat the SMP key check. Firm 1 is the YAML-seeded firm
        // from topology-a.yml; we reuse it for all SMP test accounts.
        registerAccount(1001, "ACME");
        registerAccount(1002, "ACME_DESK1");
        registerAccount(1003, "ACME_DESK2");
        registerAccount(2001, "OTHER");

        client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        client3 = additionalArtioOrderEntryClient("ARTIOCLIENT3");
    }

    private void registerAccount(final int id, final String tag) throws Exception {
        if (membershipService.findAccount(id).isPresent()) {
            return;
        }
        // Ensure firm 1 exists; SMP tests treat ACCOUNT as the key so firm
        // affiliation doesn't matter, but createAccount requires firmId to
        // reference a real firm.
        if (membershipService.findFirm(1).isEmpty()) {
            membershipService.createFirm(
                    new NewFirmRequest(1, "smp-firm", false),
                    Principal.SYSTEM, "SMP test setup").get();
        }
        membershipService.createAccount(
                NewAccountRequest.of(id, 1, tag),
                Principal.SYSTEM, "SMP test setup").get();
    }

    // ---------- helpers ----------

    private static Encoder newLimit(final String clOrdId, final char side, final String qty,
                                     final String price, final String account) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side(side)
                .orderType('2')
                .quantity(qty)
                .price(price)
                .account(account)
                .build();
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    // ---------- AC-SMP-01 (system): CANCEL_BOTH account match cancels both ----------

    /// ST-SMP-01: ARTIOCLIENT1 rests a sell, ARTIOCLIENT2 sends a crossing buy
    /// with the same Account tag. SMP CANCEL_BOTH cancels both orders.
    @Test
    @DisplayName("cancel both same account cancels both sides")
    void cancelBothSameAccountCancelsBothSides() {
        String sellId = id();
        String buyId  = id();

        artioOrderEntryClient.send(newLimit(sellId, '2', "100", "100", "ACME"), sellId);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        client2.send(newLimit(buyId, '1', "100", "100", "ACME"), buyId);

        FixView sellCancel = artioOrderEntryClient.awaitExecReportWithType(sellId, '4', TIMEOUT);
        FixView buyCancel  = client2.awaitExecReportWithType(buyId,  '4', TIMEOUT);

        assertThat(sellCancel).isCancelled().hasClOrdId(sellId);
        assertThat(buyCancel).isCancelled().hasClOrdId(buyId);
        // T-0227: a cancelled order has nothing left open. The resting order used to be
        // reported with LeavesQty (151) = its cancelled quantity, 100.
        for (final FixView cancel : new FixView[] {sellCancel, buyCancel}) {
            org.assertj.core.api.Assertions.assertThat(cancel.getChar(FixTags.ORD_STATUS)).isEqualTo('4');
            org.assertj.core.api.Assertions.assertThat(cancel.getInt(FixTags.LEAVES_QTY)).as("LeavesQty").isZero();
            org.assertj.core.api.Assertions.assertThat(cancel.getInt(FixTags.CUM_QTY)).as("CumQty").isZero();
        }
    }

    // ---------- AC-SMP-05 (system): ACCOUNT key — different accounts fill ----------

    /// ST-SMP-02: Different Account tags — SMP at ACCOUNT key must not block.
    /// Both sides fill normally.
    @Test
    @DisplayName("cancel both different account fills normally")
    void cancelBothDifferentAccountFillsNormally() {
        String sellId = id();
        String buyId  = id();

        artioOrderEntryClient.send(newLimit(sellId, '2', "100", "100", "ACME_DESK1"), sellId);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        client2.send(newLimit(buyId, '1', "100", "100", "ACME_DESK2"), buyId);

        FixView buyFill = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        FixView sellFill = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        assertThat(buyFill).hasExecType('F').hasClOrdId(buyId)
                .hasFillQty(new BigDecimal("100"));
        assertThat(sellFill).hasExecType('F').hasClOrdId(sellId)
                .hasFillQty(new BigDecimal("100"));
    }

    // ---------- AC-SMP-07 (system): third-party resting liquidity is untouched ----------

    /// ST-SMP-03: ARTIOCLIENT1 rests an ask with the SMP account, ARTIOCLIENT3
    /// rests a second ask at the same price with a different account.
    /// ARTIOCLIENT2 sends a crossing buy with the SMP account. SMP cancels
    /// the aggressor and the matching resting order; the third-party resting
    /// order is untouched.
    @Test
    @DisplayName("cancel both third party resting liquidity untouched")
    void cancelBothThirdPartyRestingLiquidityUntouched() {
        String blockedSellId = id();
        String thirdPartySellId = id();
        String buyId = id();

        // Same-account sell (will be cancelled by SMP)
        artioOrderEntryClient.send(newLimit(blockedSellId, '2', "50", "100", "ACME"), blockedSellId);
        assertThat(artioOrderEntryClient.awaitExecReport(blockedSellId, TIMEOUT)).isNew();

        // Third-party sell at same price (different account)
        client3.send(newLimit(thirdPartySellId, '2', "50", "100", "OTHER"), thirdPartySellId);
        assertThat(client3.awaitExecReport(thirdPartySellId, TIMEOUT)).isNew();

        // Aggressor buy with the SMP account — matches the blocked sell first
        client2.send(newLimit(buyId, '1', "50", "100", "ACME"), buyId);

        FixView blockedCancel = artioOrderEntryClient.awaitExecReportWithType(blockedSellId, '4', TIMEOUT);
        FixView aggressorCancel = client2.awaitExecReportWithType(buyId, '4', TIMEOUT);

        assertThat(blockedCancel).isCancelled();
        assertThat(aggressorCancel).isCancelled();

        // Third-party order is still open — only the New ack should have been received
        java.util.List<FixView> thirdPartyMsgs = client3.capturedMessages().stream()
                .filter(m -> m.isSetField(FixTags.CL_ORD_ID)
                        && thirdPartySellId.equals(m.getString(FixTags.CL_ORD_ID)))
                .toList();
        org.assertj.core.api.Assertions.assertThat(thirdPartyMsgs)
            .as("third-party order receives only New ack, no fill or cancel")
            .hasSize(1);
    }
}
