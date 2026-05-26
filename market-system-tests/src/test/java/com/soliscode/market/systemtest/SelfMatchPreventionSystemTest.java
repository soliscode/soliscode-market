package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.Account;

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
class SelfMatchPreventionSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private InMemoryMembershipService membershipService;

    private FixTestClient client2;
    private FixTestClient client3;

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

        client2 = additionalOrderEntryClient("CLIENT2");
        client3 = additionalOrderEntryClient("CLIENT3");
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

    @AfterEach
    void stopExtraClients() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
        if (client3 != null) {
            client3.stop();
            client3 = null;
        }
    }

    // ---------- helpers ----------

    private static Message newLimit(final String clOrdId, final char side, final String qty, final String price,
                                    final String account) {
        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side(side)
                .orderType('2')
                .quantity(qty)
                .price(price)
                .build();
        nos.setString(Account.FIELD, account);
        return nos;
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    // ---------- AC-SMP-01 (system): CANCEL_BOTH account match cancels both ----------

    /// ST-SMP-01: CLIENT1 rests a sell, CLIENT2 sends a crossing buy with the
    /// same Account tag. SMP CANCEL_BOTH cancels both orders.
    @Test
    void cancelBoth_sameAccount_cancelsBothSides() {
        String sellId = id();
        String buyId  = id();

        orderEntryClient.send(newLimit(sellId, '2', "100", "100", "ACME"));
        assertThat(orderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        client2.send(newLimit(buyId, '1', "100", "100", "ACME"));

        Message sellCancel = orderEntryClient.awaitExecReportWithType(sellId, '4', TIMEOUT);
        Message buyCancel  = client2.awaitExecReportWithType(buyId,  '4', TIMEOUT);

        assertThat(sellCancel).isCancelled().hasClOrdId(sellId);
        assertThat(buyCancel).isCancelled().hasClOrdId(buyId);
    }

    // ---------- AC-SMP-05 (system): ACCOUNT key — different accounts fill ----------

    /// ST-SMP-02: Same firm (different sessions are different firms here) with
    /// different Account tags — SMP at ACCOUNT key must not block. Both sides
    /// fill normally.
    @Test
    void cancelBoth_differentAccount_fillsNormally() {
        String sellId = id();
        String buyId  = id();

        orderEntryClient.send(newLimit(sellId, '2', "100", "100", "ACME_DESK1"));
        assertThat(orderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        client2.send(newLimit(buyId, '1', "100", "100", "ACME_DESK2"));

        Message buyFill = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        Message sellFill = orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        assertThat(buyFill).hasExecType('F').hasClOrdId(buyId)
                .hasFillQty(new BigDecimal("100"));
        assertThat(sellFill).hasExecType('F').hasClOrdId(sellId)
                .hasFillQty(new BigDecimal("100"));
    }

    // ---------- AC-SMP-07 (system): third-party resting liquidity is untouched ----------

    /// ST-SMP-03: CLIENT1 rests an ask with the SMP account, CLIENT3 rests a
    /// second ask at the same price with a different account. CLIENT2 sends a
    /// crossing buy with the SMP account. SMP cancels the aggressor and the
    /// matching resting order; the third-party resting order is untouched.
    @Test
    void cancelBoth_thirdPartyRestingLiquidity_untouched() {
        String blockedSellId = id();
        String thirdPartySellId = id();
        String buyId = id();

        // Same-account sell (will be cancelled by SMP)
        orderEntryClient.send(newLimit(blockedSellId, '2', "50", "100", "ACME"));
        assertThat(orderEntryClient.awaitExecReport(blockedSellId, TIMEOUT)).isNew();

        // Third-party sell at same price (different account)
        client3.send(newLimit(thirdPartySellId, '2', "50", "100", "OTHER"));
        assertThat(client3.awaitExecReport(thirdPartySellId, TIMEOUT)).isNew();

        // Aggressor buy with the SMP account — matches the blocked sell first
        client2.send(newLimit(buyId, '1', "50", "100", "ACME"));

        Message blockedCancel = orderEntryClient.awaitExecReportWithType(blockedSellId, '4', TIMEOUT);
        Message aggressorCancel = client2.awaitExecReportWithType(buyId, '4', TIMEOUT);

        assertThat(blockedCancel).isCancelled();
        assertThat(aggressorCancel).isCancelled();

        // Third-party order is still open — only the New ack should have been received
        java.util.List<Message> thirdPartyMsgs = client3.capturedMessages().stream()
                .filter(m -> {
                    try {
                        return m.isSetField(quickfix.field.ClOrdID.FIELD)
                            && thirdPartySellId.equals(m.getString(quickfix.field.ClOrdID.FIELD));
                    } catch (quickfix.FieldNotFound e) {
                        return false;
                    }
                })
                .toList();
        org.assertj.core.api.Assertions.assertThat(thirdPartyMsgs)
            .as("third-party order receives only New ack, no fill or cancel")
            .hasSize(1);
    }
}
