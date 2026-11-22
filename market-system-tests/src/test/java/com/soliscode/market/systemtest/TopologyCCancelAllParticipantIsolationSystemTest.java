/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 023 / T-0062 — verifies that the matching layer's
/// `participantOrders` index is keyed on a stable `participantId` and
/// not on the volatile `sessionId`. Pre-T-0062 a `CancelOnDisconnect`
/// fired by a session whose process-local `sessionId` happens to
/// coincide with a prior process's `sessionId` would cancel BOTH the
/// disconnecting participant's fresh orders AND the prior
/// participant's restart-survivors. Post-T-0062 the two participants
/// hold distinct `participantId`s (allocated by
/// `ParticipantIdAllocator` from their respective `senderCompID`s) and
/// each sits in its own `participantOrders` bucket; the CoD-fired
/// `CancelAll` cancels only the disconnecting participant's orders.
///
/// T-0131 — transport migrated to Artio. Each programmatically-booted
/// context provides its own embedded `MediaDriver` bean; clients are
/// constructed via `ctx.getBean(MediaDriver.class).aeronDirectoryName()`.
@Tag("system")
class TopologyCCancelAllParticipantIsolationSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT1_COMP_ID = "ARTIORCCLIENT1"; // CoD disabled
    private static final String CLIENT2_COMP_ID = "ARTIORCCLIENT2"; // CoD enabled

    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    @Test
    @DisplayName("cancel on disconnect does not cancel prior process survivors when session id coincides")
    void cancelOnDisconnectDoesNotCancelPriorProcessSurvivorsWhenSessionIdCoincides()
            throws Exception {
        Path dir = Files.createTempDirectory("rc-codisolation-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        // ---- Context 1: CLIENT1 (CoD disabled) submits two GTC bids,
        // then exits cleanly. The orders survive into the matching layer's
        // persistent state and resume on restart. ----
        String survivor1 = UUID.randomUUID().toString().substring(0, 8);
        String survivor2 = UUID.randomUUID().toString().substring(0, 8);
        int oePort1 = SharedPortAllocator.allocate();
        int mdPort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(ctx1, oePort1, CLIENT1_COMP_ID, ctx1.getBean(MediaDriver.class));

            client1.send(gtcBid(survivor1, "1"), survivor1);
            assertThat(execType(client1.awaitExecReport(survivor1, TIMEOUT)))
                    .as("first GTC bid acknowledged in ctx1").isEqualTo('0');

            client1.send(gtcBid(survivor2, "1"), survivor2);
            assertThat(execType(client1.awaitExecReport(survivor2, TIMEOUT)))
                    .as("second GTC bid acknowledged in ctx1").isEqualTo('0');
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: CLIENT2 (CoD enabled) connects on a fresh process.
        // Submits one GTC bid then disconnects; the CoD-fired CancelAll must
        // cancel only CLIENT2's bid, leaving CLIENT1's two survivors resting
        // on the book. ----
        String fresh = UUID.randomUUID().toString().substring(0, 8);
        int oePort2 = SharedPortAllocator.allocate();
        int mdPort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            MediaDriver driver2 = ctx2.getBean(MediaDriver.class);
            client2 = startClient(ctx2, oePort2, CLIENT2_COMP_ID, driver2);

            client2.send(gtcBid(fresh, "2"), fresh);
            assertThat(execType(client2.awaitExecReport(fresh, TIMEOUT)))
                    .as("CLIENT2's GTC bid acknowledged").isEqualTo('0');

            // Disconnect — fires CoD CancelAll for the session.
            // Post-T-0062 + the T-0131 participantId-stamp fix: cancels only
            // `fresh` because CLIENT2's participantId is distinct from CLIENT1's.
            client2.stop();
            client2 = null;

            // Give the CoD path time to dispatch and the matching
            // engine time to process.
            LockSupport.parkNanos(750_000_000L);

            // Verify CLIENT1's survivors are still on the book by having
            // CLIENT1 reconnect and submit a crossing sell.
            client1 = startClient(ctx2, oePort2, CLIENT1_COMP_ID, driver2);
            String crossingSell = UUID.randomUUID().toString().substring(0, 8);
            client1.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(crossingSell).symbol("AAPL").side('2')
                    .orderType('2').quantity("200").price("1").build(), crossingSell);

            FixView fill = client1.awaitExecReportWithType(crossingSell, 'F', TIMEOUT);
            assertThat(execType(fill))
                    .as("crossing sell fully fills against CLIENT1's two "
                            + "200-qty surviving GTC bids — proving CoD-fired "
                            + "CancelAll on CLIENT2's session did NOT cancel "
                            + "CLIENT1's restart-survivors despite the recycled "
                            + "sessionId (ADR 023 / T-0062).")
                    .isEqualTo('F');
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            if (client2 != null) {
                client2.stop();
            }
            ctx2.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static Encoder gtcBid(final String clOrdId, final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price(price)
                .timeInForce('1') // GTC
                .build();
    }

    private static ConfigurableApplicationContext startContext(
            final int oePort, final int mdPort,
            final String commandLogPath, final String eventLogPath, final String snapshotPath) {
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + mdPort,
                        "--market.persistence.command-log-path=" + commandLogPath,
                        "--market.persistence.event-log-path=" + eventLogPath,
                        "--market.persistence.snapshot-path=" + snapshotPath,
                        "--market.persistence.enabled=true");
    }

    private static ArtioFixTestClient startClient(final ConfigurableApplicationContext venue,
                                                  final int port, final String senderCompId,
            final MediaDriver mediaDriver) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", port, senderCompId, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                mediaDriver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        // T-0199: the first business message must not race the venue's session acquisition.
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, senderCompId, Duration.ofSeconds(10));
        return client;
    }


    private static char execType(final FixView m) {
        if (!m.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType missing on " + m);
        }
        return m.getChar(FixTags.EXEC_TYPE);
    }
}
