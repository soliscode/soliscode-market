/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.AdminRestTopologyASystemTest;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0193 — the legacy admin REST kill-switch, unblock and participant endpoints act on exactly the
/// target in their path.
///
/// Two participants in different firms (`ARTIOACLIENT1` / firm 1, `ARTIOACLIENT2` / firm 2) trade
/// over real FIX sessions while the endpoints are driven over HTTP. Each scenario acts on one
/// participant and checks that the other can still trade, then undoes the action and checks the
/// first can trade again.
class AdminKillSwitchRestTargetSystemTest extends AdminRestTopologyASystemTest {

    private static final String API_KEY = "test-admin-secret-key";
    private static final String ACCEPTOR = "AMARKET";
    private static final String CLIENT1 = "ARTIOACLIENT1";
    private static final String CLIENT2 = "ARTIOACLIENT2";
    private static final int FIRM1 = 1;
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Principal CLEANUP =
            new Principal("t0193-cleanup", Set.of("VENUE_OPERATOR"), "test:t0193");

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    @Autowired
    private ConfigurableApplicationContext context;

    @Autowired
    private MarketStateManager marketStateManager;

    @Autowired
    private KillSwitchRegistry killSwitchRegistry;

    @Autowired
    private MembershipService membershipService;

    @Value("${market.order-entry.port}")
    private int orderEntryPort;

    private ArtioFixTestClient client1;
    private ArtioFixTestClient client2;

    @BeforeAll
    void startMarketAndClients() {
        marketStateManager.open();
        client1 = startClient(CLIENT1);
        client2 = startClient(CLIENT2);
    }

    @AfterAll
    void stopClients() {
        if (client1 != null) {
            client1.stop();
        }
        if (client2 != null) {
            client2.stop();
        }
    }

    @BeforeEach
    void clearCaptured() {
        client1.clearCaptured();
        client2.clearCaptured();
    }

    @AfterEach
    void restore() throws Exception {
        killSwitchRegistry.clearAll();
        membershipService.resumeFirm(FIRM1, CLEANUP, "t0193 cleanup").get();
    }

    @Test
    @DisplayName("kill switch session blocks only that session and unblock restores it")
    void killSwitchSessionBlocksOnlyThatSessionAndUnblockRestoresIt() throws Exception {
        assertThat(post("/admin/kill-switch/session/" + CLIENT1).statusCode()).isEqualTo(200);

        assertThat(submit(client1)).as("killed session").isEqualTo('8');
        assertThat(submit(client2)).as("other session").isEqualTo('0');

        assertThat(post("/admin/kill-switch/session/" + CLIENT1 + "/unblock").statusCode()).isEqualTo(200);
        assertThat(submit(client1)).as("unblocked session").isEqualTo('0');
    }

    @Test
    @DisplayName("kill switch firm blocks only that firm and unblock restores it")
    void killSwitchFirmBlocksOnlyThatFirmAndUnblockRestoresIt() throws Exception {
        assertThat(post("/admin/kill-switch/firm/" + FIRM1).statusCode()).isEqualTo(200);

        assertThat(submit(client1)).as("killed firm's session").isEqualTo('8');
        assertThat(submit(client2)).as("other firm's session").isEqualTo('0');

        assertThat(post("/admin/kill-switch/firm/" + FIRM1 + "/unblock").statusCode()).isEqualTo(200);
        assertThat(submit(client1)).as("unblocked firm's session").isEqualTo('0');
    }

    @Test
    @DisplayName("unblocking one session leaves another blocked session blocked")
    void unblockingOneSessionLeavesAnotherBlockedSessionBlocked() throws Exception {
        post("/admin/kill-switch/session/" + CLIENT1);
        post("/admin/kill-switch/session/" + CLIENT2);

        assertThat(post("/admin/kill-switch/session/" + CLIENT2 + "/unblock").statusCode()).isEqualTo(200);

        assertThat(submit(client2)).as("unblocked session").isEqualTo('0');
        assertThat(submit(client1)).as("still-blocked session").isEqualTo('8');
    }

    @Test
    @DisplayName("suspend participant suspends only that participant and unsuspend restores it")
    void suspendParticipantSuspendsOnlyThatParticipantAndUnsuspendRestoresIt() throws Exception {
        assertThat(post("/admin/participants/" + CLIENT1 + "/suspend").statusCode()).isEqualTo(200);

        assertThat(submit(client1)).as("suspended participant").isEqualTo('8');
        assertThat(submit(client2)).as("other participant").isEqualTo('0');

        assertThat(post("/admin/participants/" + CLIENT1 + "/unsuspend").statusCode()).isEqualTo(200);
        assertThat(submit(client1)).as("unsuspended participant").isEqualTo('0');
    }

    @Test
    @DisplayName("comp id queries resolve live sessions and 404 unknown comp ids")
    void compIdQueriesResolveLiveSessionsAnd404UnknownCompIds() throws Exception {
        assertThat(get("/admin/participants/" + CLIENT1).statusCode()).isEqualTo(200);
        assertThat(get("/admin/sessions/" + CLIENT2).statusCode()).isEqualTo(200);

        assertThat(get("/admin/participants/NOBODY").statusCode()).isEqualTo(404);
        assertThat(get("/admin/sessions/NOBODY").statusCode()).isEqualTo(404);
        assertThat(post("/admin/kill-switch/session/NOBODY").statusCode()).isEqualTo(404);
        assertThat(submit(client1)).as("a 404 kill must not block anyone").isEqualTo('0');
    }

    // --- helpers ---

    private ArtioFixTestClient startClient(final String compId) {
        if (autowiredMediaDriver == null) {
            throw new IllegalStateException("MediaDriver missing from context");
        }
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", orderEntryPort, compId, ACCEPTOR,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                autowiredMediaDriver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        ArtioVenueSessions.awaitAcquired(context, ACCEPTOR, compId, Duration.ofSeconds(10));
        return client;
    }

    /// Sends a small resting buy far from the market and returns the ExecType of its report.
    private static char submit(final ArtioFixTestClient client) {
        String id = UUID.randomUUID().toString().substring(0, 8);
        client.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("1").build(), id);
        return client.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE);
    }

    private HttpResponse<String> post(final String path) throws Exception {
        return http.send(request(path).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(final String path) throws Exception {
        return http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(final String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + adminPort + path))
                .header("X-Admin-Key", API_KEY)
                .timeout(TIMEOUT);
    }
}
