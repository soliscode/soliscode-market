package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.test.AdminRestTopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;

import quickfix.SessionSettings;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 031 Phase 4.2 — verifies that sessions added via
/// `MembershipService.addSession(...)` at runtime accept logons without
/// restart, and that each firm's sessions are isolated.
///
/// Negative cases (unknown sender, removed session) are covered
/// exhaustively by `MembershipAcceptorSessionProviderTest` in
/// market-session — running them here too would add a 10-second logon
/// timeout per case for no additional signal.
class DynamicSessionAcceptanceSystemTest extends AdminRestTopologyASystemTest {

    private static final Principal ADMIN =
            new Principal("test", Set.of("VENUE_OPERATOR"), "test:phase4.2");

    @Autowired
    private MembershipService membershipService;

    @Value("${market.order-entry.port}")
    private int orderEntryPort;

    @Test
    void runtimeAddedSession_canLogIn_withoutRestart() throws Exception {
        String targetCompId = "DYN-CLIENT-1";
        String senderCompId = "AMARKET";

        assertThat(membershipService.findSession(senderCompId, targetCompId)).isEmpty();

        membershipService.addSession(
                new NewSessionRequest(targetCompId, senderCompId, /*firmId=*/ 1,
                        SessionType.ORDER_ENTRY, Set.of(), /*cancelOnDisconnect=*/ false),
                ADMIN, "Phase 4.2 happy path").get();

        assertThat(membershipService.findSession(senderCompId, targetCompId))
                .as("session should be in the membership overlay after addSession")
                .isPresent();

        SessionSettings settings = FixTestClient.buildInitiatorSettings(
                orderEntryPort, targetCompId, senderCompId);
        FixTestClient client = new FixTestClient(settings, targetCompId, senderCompId);
        try {
            client.start();
            assertThat(client.getSessionId().getSenderCompID()).isEqualTo(targetCompId);
        } finally {
            client.stop();
        }
    }

    @Test
    void removeSession_forcesActiveClientToLogout() throws Exception {
        String targetCompId = "REM-FORCE-1";
        String senderCompId = "AMARKET";

        membershipService.addSession(
                new NewSessionRequest(targetCompId, senderCompId, /*firmId=*/ 1,
                        SessionType.ORDER_ENTRY, Set.of(), /*cancelOnDisconnect=*/ false),
                ADMIN, "Phase 4.3 force-logout test").get();

        SessionSettings settings = FixTestClient.buildInitiatorSettings(
                orderEntryPort, targetCompId, senderCompId);
        FixTestClient client = new FixTestClient(settings, targetCompId, senderCompId);
        try {
            client.start();
            assertThat(client.getSessionId().getSenderCompID()).isEqualTo(targetCompId);

            // Operator removes the session — acceptor must force-disconnect the client.
            membershipService.removeSession(senderCompId, targetCompId, ADMIN,
                    "Phase 4.3 force-logout test").get();

            // 20s (not 5s): the venue disconnect is synchronous, but the
            // QFJ client's socket-close detection can lag under full-suite
            // parallel-fork contention. The disconnect itself is verified;
            // this only widens the detection window.
            client.awaitLogout(Duration.ofSeconds(20));
        } finally {
            client.stop();
        }
    }

    @Test
    void twoFirmsEachWithSession_eachLogsIn() throws Exception {
        // Two firms, each with a runtime-added session. Verifies that the
        // per-session membership lookup is correctly keyed on (sender,
        // target) and that sessions across firms don't collide.
        int firmId2 = 77;
        membershipService.createFirm(
                new NewFirmRequest(firmId2, "Second Firm", false),
                ADMIN, "phase4.2 two-firm").get();

        String clientA = "TWO-FIRM-A";
        String clientB = "TWO-FIRM-B";
        String sender = "AMARKET";

        membershipService.addSession(
                new NewSessionRequest(clientA, sender, /*firmId=*/ 1,
                        SessionType.ORDER_ENTRY, Set.of(), false),
                ADMIN, "phase4.2 firm1").get();
        membershipService.addSession(
                new NewSessionRequest(clientB, sender, firmId2,
                        SessionType.ORDER_ENTRY, Set.of(), false),
                ADMIN, "phase4.2 firm2").get();

        FixTestClient ca = new FixTestClient(
                FixTestClient.buildInitiatorSettings(orderEntryPort, clientA, sender),
                clientA, sender);
        FixTestClient cb = new FixTestClient(
                FixTestClient.buildInitiatorSettings(orderEntryPort, clientB, sender),
                clientB, sender);
        try {
            ca.start();
            cb.start();
            assertThat(ca.getSessionId().getSenderCompID()).isEqualTo(clientA);
            assertThat(cb.getSessionId().getSenderCompID()).isEqualTo(clientB);
        } finally {
            try { ca.stop(); } finally { cb.stop(); }
        }
    }
}
