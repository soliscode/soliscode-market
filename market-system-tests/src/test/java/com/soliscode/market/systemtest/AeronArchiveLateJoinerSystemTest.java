package com.soliscode.market.systemtest;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.MarketDataRelayApplication;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import quickfix.Message;
import quickfix.field.MsgType;
import quickfix.field.NoMDEntries;
import quickfix.field.RptSeq;
import quickfix.field.Symbol;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0010 end-to-end archive late-joiner test.
///
/// Verifies that a relay which starts AFTER the primary has been publishing
/// to Aeron correctly replays all missed frames from the Aeron Archive
/// before joining the live stream — with no gap.
///
/// Scenario:
/// 1. Start `ArchivingMediaDriver` with `spiesSimulateConnection(true)` so
///    the archive spy counts as a subscriber and the primary can publish
///    even before any real relay is connected.
/// 2. Boot the primary (`topology-c-primary`) with archive settings.
/// 3. Open the market and submit a resting limit order — the initial
///    `SNAPSHOT + DUMP_END + DELTA` sequence is archived.
/// 4. Boot the relay (`topology-c-relay`) with the same archive settings.
///    `AeronArchiveReplay` subscribes to the live stream immediately, queries
///    the current recording position, starts a bounded replay to that position,
///    and continues on the live stream after the replay image closes.
/// 5. Assert that after `archiveReplayComplete` and `relayReady` are both
///    `true`, the relay's market-data snapshot reflects the pre-relay order.
/// 6. Submit a second order live and verify the incremental delta arrives
///    through the relay's FIX market-data acceptor.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AeronArchiveLateJoinerSystemTest {

    private static final Duration TIMEOUT              = Duration.ofSeconds(10);
    private static final Duration RELAY_READY_TIMEOUT  = Duration.ofSeconds(30);
    private static final int      LIVE_STREAM_ID       = 1001;
    private static final int      REPLAY_STREAM_ID     = 1002;
    private static final int      ARCHIVE_CTRL_STREAM  = 200;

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
    private FixTestClient orderEntryClient;
    private MarketDataTestClient marketDataClient;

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

        // Pre-create the archive mark file with a valid SBE header and semantic version so
        // that Aeron 1.47.5 takes the "existing file" code path, which provides a non-null
        // IntConsumer lambda. Without this, Aeron passes null for versionCheck when creating
        // a new mark file, which agrona 2.4.0 rejects with requireNonNull.
        // Layout: bytes 0-7 = SBE MessageHeader (templateId=200, schemaId=100),
        //         bytes 8-11 = SemanticVersion.compose(3,1,0)=0x00030100 (little-endian),
        //         bytes 12-23 = zeros (activityTimestamp=0 → file appears inactive).
        Files.write(Path.of(archiveDir + File.separator + "archive-mark.dat"),
                new byte[] {
                    0x00, 0x00,                // blockLength
                    (byte) 0xC8, 0x00,         // templateId = 200 (little-endian)
                    (byte) 0x64, 0x00,         // schemaId  = 100 (little-endian)
                    0x00, 0x00,                // schema version
                    0x00, 0x01, 0x03, 0x00,    // SEMANTIC_VERSION compose(3,1,0) = 0x00030100
                    0x00, 0x00, 0x00, 0x00,    // padding
                    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00 // activityTimestamp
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
        orderEntryClient = new FixTestClient(
                FixTestClient.buildInitiatorSettings(oePort, "CCLIENT1", "CMARKET"),
                "CCLIENT1", "CMARKET");
        orderEntryClient.start();

        String preRelayOrder = "ARCH-PRE-1";
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(preRelayOrder).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("100").build());
        orderEntryClient.awaitExecReport(preRelayOrder, TIMEOUT);

        // Boot the relay. AeronArchiveReplay queries the current recording
        // position, replays from 0 to that position (bounded), then continues
        // on the live subscription — no sleep needed.
        relayContext = bootRelay();
        awaitRelayReady(relayContext, RELAY_READY_TIMEOUT);

        marketDataClient = new MarketDataTestClient(
                MarketDataTestClient.buildInitiatorSettings(mdPort, "CMDCLIENT1", "CMARKET"),
                "CMDCLIENT1", "CMARKET");
        marketDataClient.start();
    }

    @AfterAll
    void teardown() {
        safeStop(orderEntryClient);
        safeStop(marketDataClient);
        if (relayContext   != null) { relayContext.close(); }
        if (primaryContext != null) { primaryContext.close(); }
        if (archivingMediaDriver != null) { archivingMediaDriver.close(); }
    }

    /// AC-T0010-1: snapshot received through relay reflects order placed
    /// before relay started (archive replay delivered SNAPSHOT + DUMP_END +
    /// DELTA to the relay's depth cache).
    ///
    /// AC-T0010-2: a subsequent live order's DELTA also arrives through the
    /// relay (confirms seamless transition from replay to live subscription).
    @Test
    void lateJoinRelay_receivesArchivedDepth_thenLiveDeltas() throws Exception {
        // Incremental subscribe triggers an initial 35=W snapshot from the
        // relay's depth cache — which must reflect the pre-relay order.
        marketDataClient.subscribeIncremental("AAPL");
        Message snap = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);

        assertThat(snap.getHeader().getString(MsgType.FIELD)).isEqualTo("W");
        assertThat(snap.getString(Symbol.FIELD)).isEqualTo("AAPL");
        // Depth cache reflects the buy placed before relay started.
        assertThat(snap.getInt(NoMDEntries.FIELD)).isGreaterThanOrEqualTo(1);
        long baselineSeq = snap.isSetField(RptSeq.FIELD) ? snap.getInt(RptSeq.FIELD) : 0L;

        // Submit a live order and verify the incremental delta is delivered.
        String liveOrder = "ARCH-LIVE-1";
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(liveOrder).symbol("AAPL").side('2').orderType('2')
                .quantity("30").price("120").build());
        orderEntryClient.awaitExecReport(liveOrder, TIMEOUT);

        Message inc = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.getHeader().getString(MsgType.FIELD)).isEqualTo("X");
        assertThat(inc.getInt(RptSeq.FIELD)).isGreaterThan((int) baselineSeq);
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

    private static void safeStop(final FixTestClient c) {
        if (c != null) {
            try { c.stop(); } catch (Exception ignore) { /* shutdown */ }
        }
    }

    private static void safeStop(final MarketDataTestClient c) {
        if (c != null) {
            try { c.stop(); } catch (Exception ignore) { /* shutdown */ }
        }
    }
}
