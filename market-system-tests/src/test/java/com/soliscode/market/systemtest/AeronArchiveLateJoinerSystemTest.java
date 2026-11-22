/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.MarketDataRelayApplication;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.driver.MediaDriver;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatIncremental;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0010 end-to-end archive late-joiner test.
///
/// Verifies that a relay which starts AFTER the primary has been publishing
/// to Aeron correctly replays all missed frames from the Aeron Archive
/// before joining the live stream — with no gap.
///
/// T-0131 — transport migrated to Artio. The test's `ArchivingMediaDriver`
/// is the relay-channel Aeron driver (separate from each context's Artio
/// embedded `MediaDriver`); the FIX clients connect via the contexts'
/// respective Artio drivers (`ctx.getBean(MediaDriver.class)`).
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AeronArchiveLateJoinerSystemTest {

    private static final Duration TIMEOUT              = Duration.ofSeconds(10);
    private static final Duration RELAY_READY_TIMEOUT  = Duration.ofSeconds(30);
    private static final int      LIVE_STREAM_ID       = 1001;
    private static final int      REPLAY_STREAM_ID     = 1002;
    private static final int      ARCHIVE_CTRL_STREAM  = 200;

    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    private final int    oePort              = SharedPortAllocator.allocate();
    private final int    mdPort              = SharedPortAllocator.allocate();
    private final int    archiveCtrlPort     = SharedPortAllocator.allocate();
    private final int    archiveReplPort     = SharedPortAllocator.allocate();
    // Aeron Archive requires UDP for its control and replication channels.
    private final String archiveCtrlChannel
            = "aeron:udp?endpoint=localhost:" + archiveCtrlPort;
    private final String archiveReplChannel
            = "aeron:udp?endpoint=localhost:" + archiveReplPort;

    private String baseDir;
    private String aeronDir;
    private ArchivingMediaDriver archivingMediaDriver;
    private ConfigurableApplicationContext primaryContext;
    private ConfigurableApplicationContext relayContext;
    private ArtioFixTestClient orderEntryClient;
    private ArtioMarketDataTestClient marketDataClient;

    @BeforeAll
    void setup() throws Exception {
        baseDir  = System.getProperty("java.io.tmpdir")
                + File.separator + "market-archive-test-"
                + ProcessHandle.current().pid()
                + "-" + System.nanoTime();
        aeronDir = baseDir + File.separator + "aeron";
        String archiveDir = baseDir + File.separator + "archive";
        Files.createDirectories(Path.of(aeronDir));
        Files.createDirectories(Path.of(archiveDir));

        // Pre-create the archive mark file with a valid SBE header (Aeron 1.47.5
        // "existing file" code path requires it; without it agrona 2.4.0 rejects
        // the null IntConsumer lambda).
        Files.write(Path.of(archiveDir + File.separator + "archive-mark.dat"),
                new byte[] {
                    0x00, 0x00,
                    (byte) 0xC8, 0x00,
                    (byte) 0x64, 0x00,
                    0x00, 0x00,
                    0x00, 0x01, 0x03, 0x00,
                    0x00, 0x00, 0x00, 0x00,
                    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
                });

        archivingMediaDriver = ArchivingMediaDriver.launch(
                new MediaDriver.Context()
                        .spiesSimulateConnection(true)
                        .aeronDirectoryName(aeronDir)
                        .dirDeleteOnStart(true),
                new Archive.Context()
                        .aeronDirectoryName(aeronDir)
                        .archiveDir(new java.io.File(archiveDir))
                        .controlChannel(archiveCtrlChannel)
                        .controlStreamId(ARCHIVE_CTRL_STREAM)
                        .localControlChannel("aeron:ipc")
                        .localControlStreamId(ARCHIVE_CTRL_STREAM + 1)
                        .replicationChannel(archiveReplChannel));

        primaryContext = bootPrimary();
        primaryContext.getBean(com.soliscode.market.session.MarketStateManager.class).open();

        // Connect order-entry client and place an order BEFORE relay starts.
        // The primary's AeronArchiveRecorder writes the resulting SNAPSHOT +
        // DUMP_END + DELTA sequence to the embedded archive.
        MediaDriver primaryArtioDriver = primaryContext.getBean(MediaDriver.class);
        orderEntryClient = new ArtioFixTestClient(
                "localhost", oePort, "ARTIOCCLIENT1", "CMARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                primaryArtioDriver.aeronDirectoryName());
        orderEntryClient.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        orderEntryClient.start();

        String preRelayOrder = "ARCH-PRE-1";
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(preRelayOrder).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("100").build(), preRelayOrder);
        orderEntryClient.awaitExecReport(preRelayOrder, TIMEOUT);

        // Boot the relay. AeronArchiveReplay queries the current recording
        // position, replays from 0 to that position (bounded), then continues
        // on the live subscription — no sleep needed.
        relayContext = bootRelay();
        awaitRelayReady(relayContext, RELAY_READY_TIMEOUT);

        MediaDriver relayArtioDriver = relayContext.getBean(MediaDriver.class);
        marketDataClient = new ArtioMarketDataTestClient(
                "localhost", mdPort, "ARTIOCMDCLIENT1", "CMARKET",
                ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                relayArtioDriver.aeronDirectoryName());
        marketDataClient.start();
        // T-0208: a 35=V sent before the venue's MD library acquires the session is dropped.
        com.soliscode.market.test.ArtioVenueSessions.awaitMdAcquired(relayContext, "CMARKET", "ARTIOCMDCLIENT1",
                java.time.Duration.ofSeconds(10));
    }

    @AfterAll
    void teardown() throws IOException {
        safeStop(orderEntryClient);
        safeStop(marketDataClient);
        if (relayContext   != null) { relayContext.close(); }
        if (primaryContext != null) { primaryContext.close(); }
        if (archivingMediaDriver != null) { archivingMediaDriver.close(); }
        // T-0155: delete the per-run archive/aeron tree — before this it
        // leaked ~50 MB per run into java.io.tmpdir forever.
        if (baseDir != null) {
            try (var walk = Files.walk(Path.of(baseDir))) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (final IOException e) {
                        // best-effort cleanup
                    }
                });
            }
        }
    }

    /// AC-T0010-1: snapshot received through relay reflects order placed
    /// before relay started (archive replay delivered SNAPSHOT + DUMP_END +
    /// DELTA to the relay's depth cache).
    ///
    /// AC-T0010-2: a subsequent live order's DELTA also arrives through the
    /// relay (confirms seamless transition from replay to live subscription).
    @Test
    @DisplayName("late join relay receives archived depth then live deltas")
    void lateJoinRelayReceivesArchivedDepthThenLiveDeltas() throws Exception {
        // Incremental subscribe triggers an initial 35=W snapshot from the
        // relay's depth cache — which must reflect the pre-relay order.
        marketDataClient.subscribeIncremental("AAPL");
        FixView snap = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);

        assertThat(snap.msgType()).isEqualTo("W");
        assertThat(snap.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        // Depth cache reflects the buy placed before relay started.
        assertThat(snap.getInt(FixTags.NO_MD_ENTRIES)).isGreaterThanOrEqualTo(1);
        long baselineSeq = snap.isSetField(FixTags.RPT_SEQ) ? snap.getInt(FixTags.RPT_SEQ) : 0L;

        // Submit a live order and verify the incremental delta is delivered.
        String liveOrder = "ARCH-LIVE-1";
        orderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(liveOrder).symbol("AAPL").side('2').orderType('2')
                .quantity("30").price("120").build(), liveOrder);
        orderEntryClient.awaitExecReport(liveOrder, TIMEOUT);

        FixView inc = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.msgType()).isEqualTo("X");
        assertThat(inc.getInt(FixTags.RPT_SEQ)).isGreaterThan((int) baselineSeq);
        // The live ask add must be visible in the delta.
        assertThatIncremental(inc).hasAddAskAt(new BigDecimal("120"), new BigDecimal("30"));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private ConfigurableApplicationContext bootPrimary() {
        SpringApplication app = new SpringApplication(MarketApplication.class);
        app.setAdditionalProfiles("topology-c-primary");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        return app.run(
                "--market.order-entry.port=" + oePort,
                "--market.market-data.port=0",
                "--market.persistence.command-log-path=" + baseDir + "/commands",
                "--market.persistence.event-log-path="   + baseDir + "/events",
                "--market.persistence.snapshot-path="    + baseDir + "/snapshots",
                "--market.market-data.relay-channel.aeron.media-driver-dir=" + aeronDir,
                "--market.market-data.relay-channel.aeron.driver-timeout-ms=60000",
                "--market.market-data.relay-channel.aeron.stream-id=" + LIVE_STREAM_ID,
                "--market.market-data.relay-channel.aeron.archive.control-channel=" + archiveCtrlChannel,
                "--market.market-data.relay-channel.aeron.archive.control-stream-id=" + ARCHIVE_CTRL_STREAM,
                "--market.market-data.relay-channel.aeron.archive.replay-channel=aeron:ipc",
                "--market.market-data.relay-channel.aeron.archive.replay-stream-id=" + REPLAY_STREAM_ID,
                "--market.admin.broadcast.mode=PRIMARY",
                "--market.admin.broadcast.log-path=" + baseDir + "/admin-broadcast",
                "--market.admin.broadcast.park-nanos-on-idle=100000");
    }

    private ConfigurableApplicationContext bootRelay() {
        SpringApplication app = new SpringApplication(MarketDataRelayApplication.class);
        app.setAdditionalProfiles("topology-c-relay");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        return app.run(
                "--market.market-data.port=" + mdPort,
                "--market.market-data.relay-channel.aeron.media-driver-dir=" + aeronDir,
                "--market.market-data.relay-channel.aeron.driver-timeout-ms=60000",
                "--market.market-data.relay-channel.aeron.stream-id=" + LIVE_STREAM_ID,
                "--market.market-data.relay-channel.aeron.archive.control-channel=" + archiveCtrlChannel,
                "--market.market-data.relay-channel.aeron.archive.control-stream-id=" + ARCHIVE_CTRL_STREAM,
                "--market.market-data.relay-channel.aeron.archive.replay-channel=aeron:ipc",
                "--market.market-data.relay-channel.aeron.archive.replay-stream-id=" + REPLAY_STREAM_ID,
                "--market.admin.broadcast.mode=TAILER",
                "--market.admin.broadcast.log-path=" + baseDir + "/admin-broadcast",
                "--market.admin.broadcast.park-nanos-on-idle=100000");
    }

    private static void awaitRelayReady(final ConfigurableApplicationContext ctx,
                                        final Duration timeout) {
        AtomicBoolean archiveDone = ctx.getBean("archiveReplayComplete", AtomicBoolean.class);
        AtomicBoolean relayDone   = ctx.getBean("relayReady",            AtomicBoolean.class);
        Instant deadline = Instant.now().plus(timeout);
        while (!(archiveDone.get() && relayDone.get())) {
            if (Instant.now().isAfter(deadline)) {
                throw new IllegalStateException(
                        "Relay did not become ready within " + timeout
                        + " (archiveReplayComplete=" + archiveDone.get()
                        + ", relayReady=" + relayDone.get() + ")");
            }
            Thread.onSpinWait();
        }
    }

    private static void safeStop(final ArtioFixTestClient c) {
        if (c != null) {
            try { c.stop(); } catch (final Exception ignore) { /* shutdown */ }
        }
    }

    private static void safeStop(final ArtioMarketDataTestClient c) {
        if (c != null) {
            try { c.stop(); } catch (final Exception ignore) { /* shutdown */ }
        }
    }
}
