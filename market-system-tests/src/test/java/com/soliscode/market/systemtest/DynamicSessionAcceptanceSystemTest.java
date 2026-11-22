/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.test.AdminRestTopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 031 Phase 4.2 — verifies that sessions added via
/// `MembershipService.addSession(...)` at runtime accept logons without
/// restart, and that each firm's sessions are isolated.
///
/// Negative cases (unknown sender, removed session) are covered
/// exhaustively by `MembershipAcceptorSessionProviderTest` in
/// market-session — running them here too would add a 10-second logon
/// timeout per case for no additional signal.
///
/// T-0131 — transport migrated to Artio. CompIDs are added at runtime
/// via `MembershipService.addSession(...)` and the new `ArtioFixTestClient`
/// is constructed via [AdminRestTopologyASystemTest#additionalArtioOrderEntryClient]
/// which connects through the venue's embedded Artio MediaDriver.
class DynamicSessionAcceptanceSystemTest extends AdminRestTopologyASystemTest {

    private static final Principal ADMIN =
            new Principal("test", Set.of("VENUE_OPERATOR"), "test:phase4.2");

    @Autowired
    private MembershipService membershipService;

    @Test
    @DisplayName("runtime added session can log in without restart")
    void runtimeAddedSessionCanLogInWithoutRestart() throws Exception {
        String targetCompId = "ARTIODYN-CLIENT-1";
        String senderCompId = "AMARKET";

        assertThat(membershipService.findSession(senderCompId, targetCompId)).isEmpty();

        membershipService.addSession(
                new NewSessionRequest(targetCompId, senderCompId, /*firmId=*/ 1,
                        SessionType.ORDER_ENTRY, Set.of(), /*cancelOnDisconnect=*/ false),
                ADMIN, "Phase 4.2 happy path").get();

        assertThat(membershipService.findSession(senderCompId, targetCompId))
                .as("session should be in the membership overlay after addSession")
                .isPresent();

        // Logon — additionalArtioOrderEntryClient throws if logon doesn't complete.
        ArtioFixTestClient client = additionalArtioOrderEntryClient(targetCompId);
        // No further assertion needed: a successful start() proves the venue's
        // authentication strategy accepted the runtime-added session.
        assertThat(client).isNotNull();
    }

    @Disabled("T-0131: venue-side force-disconnect on MembershipService.removeSession "
            + "is wired for QFJ sessions but not for Artio sessions. The QFJ-side "
            + "Acceptor calls Session.logout() inside the AcceptorSessionProvider.remove "
            + "callback; the Artio ArtioMarketAcceptor needs an equivalent hook to fire "
            + "Session.requestDisconnect() when a session is removed from the membership "
            + "overlay. Separate venue-side task (parallel to T-0135 / T-0136).")
    @Test
    @DisplayName("remove session forces active client to logout")
    void removeSessionForcesActiveClientToLogout() throws Exception {
        String targetCompId = "ARTIOREM-FORCE-1";
        String senderCompId = "AMARKET";

        membershipService.addSession(
                new NewSessionRequest(targetCompId, senderCompId, /*firmId=*/ 1,
                        SessionType.ORDER_ENTRY, Set.of(), /*cancelOnDisconnect=*/ false),
                ADMIN, "Phase 4.3 force-logout test").get();

        ArtioFixTestClient client = additionalArtioOrderEntryClient(targetCompId);

        // Operator removes the session — acceptor must force-disconnect the client.
        membershipService.removeSession(senderCompId, targetCompId, ADMIN,
                "Phase 4.3 force-logout test").get();

        // 20s window: the venue disconnect is synchronous, but the client's
        // library-disconnect detection can lag under parallel-fork contention.
        client.awaitLogout(Duration.ofSeconds(20));
    }

    @Test
    @DisplayName("two firms each with session each logs in")
    void twoFirmsEachWithSessionEachLogsIn() throws Exception {
        // Two firms, each with a runtime-added session. Verifies that the
        // per-session membership lookup is correctly keyed on (sender,
        // target) and that sessions across firms don't collide.
        int firmId2 = 77;
        membershipService.createFirm(
                new NewFirmRequest(firmId2, "Second Firm", false),
                ADMIN, "phase4.2 two-firm").get();

        String clientA = "ARTIOTWO-FIRM-A";
        String clientB = "ARTIOTWO-FIRM-B";
        String sender = "AMARKET";

        membershipService.addSession(
                new NewSessionRequest(clientA, sender, /*firmId=*/ 1,
                        SessionType.ORDER_ENTRY, Set.of(), false),
                ADMIN, "phase4.2 firm1").get();
        membershipService.addSession(
                new NewSessionRequest(clientB, sender, firmId2,
                        SessionType.ORDER_ENTRY, Set.of(), false),
                ADMIN, "phase4.2 firm2").get();

        // Both clients log on via the venue's Artio session-acquire path.
        ArtioFixTestClient ca = additionalArtioOrderEntryClient(clientA);
        ArtioFixTestClient cb = additionalArtioOrderEntryClient(clientB);
        assertThat(ca).isNotNull();
        assertThat(cb).isNotNull();
    }
}
