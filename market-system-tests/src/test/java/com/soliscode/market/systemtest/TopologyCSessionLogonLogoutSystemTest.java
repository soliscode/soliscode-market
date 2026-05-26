package com.soliscode.market.systemtest;

import java.time.Duration;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// Topology C port of {@code SessionLogonLogoutSystemTest}.
///
/// Three tests are ported mechanically. Two tests are disabled:
/// - {@code logout_graceful}: stopping a cached {@code additionalOrderEntryClient}
///   is unsafe in topology-C (leaves QFJ's registry in disabled state).
/// - {@code duplicateLogonForcesOldSessionOut}: re-using the same CompID via
///   {@code additionalOrderEntryClient} is not possible since the client is
///   JVM-cached.
@Tag("system")
class TopologyCSessionLogonLogoutSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Test
    void logon_succeeds_andHeartbeatsExchanged() {
        org.assertj.core.api.Assertions.assertThat(orderEntryClient).isNotNull();
        org.assertj.core.api.Assertions.assertThat(orderEntryClient.getSessionId()).isNotNull();
    }

    @Disabled("topology-c: stopping a cached additionalOrderEntryClient leaves QFJ in disabled state")
    @Test
    void logout_graceful() {
        // Requires stopping a client, which is unsafe for cached clients in topology-C.
    }

    @Disabled("topology-c: additionalOrderEntryClient is JVM-cached; same CompID cannot be re-used for duplicate logon")
    @Test
    void duplicateLogonForcesOldSessionOut() {
        // Requires two concurrent clients with the same CompID, not possible with cached clients.
    }

    @Test
    void longClOrdIdAccepted() {
        String longClOrdId = "ABCDEFGHIJ1234567890";

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(longClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("99")
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(longClOrdId, TIMEOUT);

        assertThat(report)
                .isNew()
                .hasClOrdId(longClOrdId);
    }

    @Test
    void specialCharClOrdIdAccepted() {
        String specialId = "ORD-2026/04.05_A";

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(specialId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("99")
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(specialId, TIMEOUT);

        assertThat(report)
                .isNew()
                .hasClOrdId(specialId);
    }
}
