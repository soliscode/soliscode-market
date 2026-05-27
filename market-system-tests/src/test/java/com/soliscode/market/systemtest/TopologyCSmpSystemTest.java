package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InMemoryMembershipService;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.Account;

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
@Tag("system")
class TopologyCSmpSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;
    private FixTestClient client3;

    @BeforeEach
    void registerAccountsAndClients() throws Exception {
        ensureFirmAndAccounts();
        client2 = additionalOrderEntryClient("CCLIENT2");
        client3 = additionalOrderEntryClient("CCLIENT3");
    }

    /// CANCEL_BOTH with same account: crossing orders from different sessions
    /// carrying the same Account tag are both cancelled.
    @Test
    void cancelBoth_sameAccount_cancelsBothSides() {
        String sellId = uid(), buyId = uid();

        orderEntryClient.send(limit(sellId, '2', "100", "100", "SMP_ACME"));
        assertThat(orderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        client2.send(limit(buyId, '1', "100", "100", "SMP_ACME"));

        assertThat(orderEntryClient.awaitExecReportWithType(sellId, '4', TIMEOUT))
                .isCancelled().hasClOrdId(sellId);
        assertThat(client2.awaitExecReportWithType(buyId, '4', TIMEOUT))
                .isCancelled().hasClOrdId(buyId);
    }

    /// CANCEL_BOTH with different accounts: orders with distinct Account tags
    /// are not blocked by SMP and fill normally.
    @Test
    void cancelBoth_differentAccount_fillsNormally() {
        String sellId = uid(), buyId = uid();

        orderEntryClient.send(limit(sellId, '2', "100", "100", "SMP_DESK1"));
        assertThat(orderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        client2.send(limit(buyId, '1', "100", "100", "SMP_DESK2"));

        assertThat(client2.awaitExecReportWithType(buyId, 'F', TIMEOUT))
                .hasExecType('F').hasFillQty(new BigDecimal("100"));
        assertThat(orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT))
                .hasExecType('F').hasFillQty(new BigDecimal("100"));
    }

    /// Third-party resting liquidity at the same price is unaffected when SMP
    /// cancels the aggressor and its matching resting counterpart.
    /// Re-enabled in T-0015 Phase 2 item 2: `TopologyCRelaySystemTest`
    /// now caches additional clients across the JVM via
    /// `additionalClientCache`, so cycling CCLIENT2/CCLIENT3 across tests no
    /// longer triggers QFJ's "Logon attempt when session is disabled".
    @Test
    void cancelBoth_thirdPartyRestingLiquidity_untouched() {
        String blockedSell = uid(), thirdPartySell = uid(), buyId = uid();

        orderEntryClient.send(limit(blockedSell, '2', "50", "100", "SMP_ACME"));
        assertThat(orderEntryClient.awaitExecReport(blockedSell, TIMEOUT)).isNew();

        client3.send(limit(thirdPartySell, '2', "50", "100", "SMP_OTHER"));
        assertThat(client3.awaitExecReport(thirdPartySell, TIMEOUT)).isNew();

        client2.send(limit(buyId, '1', "50", "100", "SMP_ACME"));

        assertThat(orderEntryClient.awaitExecReportWithType(blockedSell, '4', TIMEOUT))
                .isCancelled();
        assertThat(client2.awaitExecReportWithType(buyId, '4', TIMEOUT))
                .isCancelled();

        java.util.List<Message> thirdPartyMsgs = client3.capturedMessages().stream()
                .filter(m -> {
                    try {
                        return m.isSetField(quickfix.field.ClOrdID.FIELD)
                            && thirdPartySell.equals(m.getString(quickfix.field.ClOrdID.FIELD));
                    } catch (quickfix.FieldNotFound e) { return false; }
                })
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

    private static Message limit(final String clOrdId, final char side, final String qty,
                                 final String price, final String account) {
        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("TSLA").side(side)
                .orderType('2').quantity(qty).price(price).build();
        nos.setString(Account.FIELD, account);
        return nos;
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
