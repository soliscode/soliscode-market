package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of {@code DynamicSessionAcceptanceSystemTest}
/// (Feature 031 Phase 4.2).
///
/// {@code MembershipService} is retrieved from the primary context. The
/// acceptor CompID in topology-C is {@code CMARKET} (not {@code AMARKET}).
/// The order-entry port is accessed via {@link #orderEntryPort()}.
@Tag("system")
class TopologyCDynamicSessionAcceptanceSystemTest extends TopologyCRelaySystemTest {

    private static final Principal ADMIN =
            new Principal("test", Set.of("VENUE_OPERATOR"), "test:phase4.2");

    private static MembershipService membershipService() {
        return primaryContext().getBean(MembershipService.class);
    }

    @Test
    void runtimeAddedSession_canLogIn_withoutRestart() throws Exception {
        String targetCompId = "DYN-CCLIENT-1";
        String senderCompId = "CMARKET";

        assertThat(membershipService().findSession(senderCompId, targetCompId)).isEmpty();

        membershipService().addSession(
                new NewSessionRequest(targetCompId, senderCompId, /*firmId=*/ 1,
                        SessionType.ORDER_ENTRY, Set.of(), /*cancelOnDisconnect=*/ false),
                ADMIN, "Phase 4.2 happy path").get();

        assertThat(membershipService().findSession(senderCompId, targetCompId))
                .as("session should be in the membership overlay after addSession")
                .isPresent();

        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(
                        orderEntryPort(), targetCompId, senderCompId),
                targetCompId, senderCompId);
        try {
            client.start();
            assertThat(client.getSessionId().getSenderCompID()).isEqualTo(targetCompId);
        } finally {
            client.stop();
        }
    }

    @Test
    void removeSession_forcesActiveClientToLogout() throws Exception {
        String targetCompId = "REM-FORCE-C1";
        String senderCompId = "CMARKET";

        membershipService().addSession(
                new NewSessionRequest(targetCompId, senderCompId, /*firmId=*/ 1,
                        SessionType.ORDER_ENTRY, Set.of(), /*cancelOnDisconnect=*/ false),
                ADMIN, "Phase 4.3 force-logout test").get();

        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(
                        orderEntryPort(), targetCompId, senderCompId),
                targetCompId, senderCompId);
        try {
            client.start();
            assertThat(client.getSessionId().getSenderCompID()).isEqualTo(targetCompId);

            membershipService().removeSession(senderCompId, targetCompId, ADMIN,
                    "Phase 4.3 force-logout test").get();

            // 20s (not 5s): venue disconnect is synchronous; widen the
            // detection window for QFJ socket-close under fork contention.
            client.awaitLogout(Duration.ofSeconds(20));
        } finally {
            client.stop();
        }
    }

    @Test
    void twoFirmsEachWithSession_eachLogsIn() throws Exception {
        int firmId2 = 88;
        membershipService().createFirm(
                new NewFirmRequest(firmId2, "Second Firm C", false),
                ADMIN, "phase4.2 two-firm").get();

        String clientA = "TWO-FIRM-CA";
        String clientB = "TWO-FIRM-CB";
        String sender = "CMARKET";

        membershipService().addSession(
                new NewSessionRequest(clientA, sender, /*firmId=*/ 1,
                        SessionType.ORDER_ENTRY, Set.of(), false),
                ADMIN, "phase4.2 firm1").get();
        membershipService().addSession(
                new NewSessionRequest(clientB, sender, firmId2,
                        SessionType.ORDER_ENTRY, Set.of(), false),
                ADMIN, "phase4.2 firm2").get();

        FixTestClient ca = new FixTestClient(
                FixTestClient.buildInitiatorSettings(orderEntryPort(), clientA, sender),
                clientA, sender);
        FixTestClient cb = new FixTestClient(
                FixTestClient.buildInitiatorSettings(orderEntryPort(), clientB, sender),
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
