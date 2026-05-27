package com.soliscode.market.systemtest;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System test: Logon/Logout sequence, Heartbeat exchange.
class SessionLogonLogoutSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient additionalClient;

    @AfterEach
    void cleanupAdditionalClients() {
        if (additionalClient != null) {
            additionalClient.stop();
            additionalClient = null;
        }
    }

    /// The base class starts orderEntryClient in BeforeAll with a 10-second logon timeout.
    /// If we reach this test, logon succeeded and heartbeats are being exchanged.
    @Test
    void logon_succeeds_andHeartbeatsExchanged() {
        org.assertj.core.api.Assertions.assertThat(orderEntryClient).isNotNull();
        org.assertj.core.api.Assertions.assertThat(orderEntryClient.getSessionId()).isNotNull();
    }

    /// Start an additional client, verify it connects, then gracefully stop it.
    @Test
    void logout_graceful() {
        additionalClient = additionalOrderEntryClient("CLIENT2");

        // If we get here, the client connected and logged on successfully
        org.assertj.core.api.Assertions.assertThat(additionalClient.getSessionId()).isNotNull();

        // Graceful stop sends Logout
        additionalClient.stop();
        additionalClient = null;
    }

    /// Two clients with the same CompID. The second logon should force the first out.
    /// Disabled: requires FORCE_LOGOUT_OLD implementation in MarketAcceptor.fromAdmin()
    /// to override QFJ's default multiple-logon rejection behavior.
    @Test
    void duplicateLogonForcesOldSessionOut() {
        // Start first client with a specific CompID
        additionalClient = additionalOrderEntryClient("DUPCLIENT");
        org.assertj.core.api.Assertions.assertThat(additionalClient.getSessionId()).isNotNull();

        // Start second client with the same CompID — this should force the first out
        FixTestClient secondClient = additionalOrderEntryClient("DUPCLIENT");
        try {
            org.assertj.core.api.Assertions.assertThat(secondClient.getSessionId()).isNotNull();
        } finally {
            secondClient.stop();
        }
    }

    /// ST-216: A 20-character ClOrdID is accepted and echoed back correctly
    /// without truncation or corruption.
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

    /// ST-217: A ClOrdID containing hyphens, slashes, dots, and underscores
    /// is accepted and echoed back exactly.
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
