/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;
import com.soliscode.market.marketdata.fixmd.ArtioSessionResolver;
import com.soliscode.market.marketdata.fixmd.MarketDataArtioAcceptor;
import com.soliscode.market.marketdata.fixmd.MdArtioFixWriterPool;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.marketdata.fixmd.MdFixEventDispatcher;
import com.soliscode.market.marketdata.fixmd.MdFixPluginRegistry;
import com.soliscode.market.marketdata.fixmd.MdFixSubscriber;
import com.soliscode.market.marketdata.fixmd.MdFixSubscriptionRegistry;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;
import com.soliscode.market.marketdata.fixmd.plugins.fix44standard.Fix44StandardPlugin;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionExistsHandler;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.validation.AuthenticationStrategy;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;
import uk.co.real_logic.artio.validation.SessionPersistenceStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0121 Step 4 — dual-engine integration smoke for the production
/// Artio wiring.
///
/// Composes the full stack:
///
///   `FixEngine` + `FixLibrary` + [MdArtioSessionHandler] +
///   [MdArtioRequestAdapter] → [MdFixAcceptorBridge] →
///   [MdFixEventDispatcher] → [MdArtioFixWriterPool] →
///   [com.soliscode.market.marketdata.fixmd.MdArtioFixFramer] →
///   `Session.trySend`
///
/// Connects a raw TCP initiator, sends `35=A Logon` + `35=V MarketDataRequest`,
/// and asserts a `35=W MarketDataSnapshotFullRefresh` arrives back on the
/// socket carrying the requested symbol. Verifies the end-to-end production
/// wiring before the QFJ acceptor is retired in Step 5.
@Tag("integration")
@Tag("release")
final class MdArtioProductionWiringIT {

    private static final char SOH = '';
    private static final DateTimeFormatter SENDING_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final String ACCEPTOR_ID = "MD-PROD-ACCEPTOR";
    private static final String INITIATOR_ID = "CLIENT-A";
    private static final String SYMBOL = "AAPL";

    private static final String ARCHIVE_CONTROL_CHANNEL =
            "aeron:udp?endpoint=localhost:8013";
    private static final String ARCHIVE_CONTROL_RESPONSE_CHANNEL =
            "aeron:udp?endpoint=localhost:8023";
    private static final String ARCHIVE_REPLICATION_CHANNEL =
            "aeron:udp?endpoint=localhost:0";

    @Test
    void inbound35vReceivesSnapshotWBack() throws Exception {
        final int port = allocateEphemeralPort();
        final Path logDir = Files.createTempDirectory("artio-md-prod-");
        final Path archiveDir = Files.createTempDirectory("artio-md-prod-archive-");

        final DepthCacheStore depthCacheStore = newDepthCacheStore();
        final F038Stack stack = buildF038Stack(depthCacheStore);
        final MdArtioRequestAdapter adapter = new MdArtioRequestAdapter(
                stack.bridge, depthCacheStore,
                /*incrementalEnabled=*/ true,
                /*maxSubscriptionsPerSession=*/ null,
                /*maxSymbolsPerRequest=*/ null);

        final MarketDataLeaseHolder leaseHolder =
                new MarketDataLeaseHolder(new HeldLeaseManager());
        final MarketDataArtioAcceptor acceptor =
                new MarketDataArtioAcceptor(stack.writerPool, stack.bridge, leaseHolder);

        ArchivingMediaDriver driver = null;
        FixEngine engine = null;
        FixLibrary library = null;
        Thread pollThread = null;
        try {
            driver = ArchivingMediaDriver.launch(
                    new MediaDriver.Context()
                            .threadingMode(ThreadingMode.SHARED)
                            .dirDeleteOnStart(true)
                            .dirDeleteOnShutdown(true),
                    new Archive.Context()
                            .archiveDir(archiveDir.toFile())
                            .threadingMode(ArchiveThreadingMode.SHARED)
                            .controlChannel(ARCHIVE_CONTROL_CHANNEL)
                            .replicationChannel(ARCHIVE_REPLICATION_CHANNEL)
                            .deleteArchiveOnStart(true));

            final MessageValidationStrategy validation =
                    MessageValidationStrategy.targetCompId(ACCEPTOR_ID)
                            .and(MessageValidationStrategy.senderCompId(List.of(INITIATOR_ID)));

            final EngineConfiguration engineCfg = new EngineConfiguration()
                    .bindTo("127.0.0.1", port)
                    .libraryAeronChannel("aeron:ipc")
                    .logFileDir(logDir.toString())
                    .deleteLogFileDirOnStart(true)
                    .printStartupWarnings(false)
                    .lookupDefaultAcceptorfixDictionary(true)
                    .sessionPersistenceStrategy(SessionPersistenceStrategy.alwaysTransient());
            engineCfg.messageValidationStrategy(validation);
            engineCfg.authenticationStrategy(AuthenticationStrategy.of(validation));
            engineCfg.aeronContext().aeronDirectoryName(driver.mediaDriver().aeronDirectoryName());
            engineCfg.aeronArchiveContext()
                    .controlRequestChannel(ARCHIVE_CONTROL_CHANNEL)
                    .controlResponseChannel(ARCHIVE_CONTROL_RESPONSE_CHANNEL);
            engine = FixEngine.launch(engineCfg);

            final AtomicReference<Long> existingSessionId = new AtomicReference<>();
            final AtomicReference<Session> acquiredSession = new AtomicReference<>();
            final SessionAcquireHandler acquireHandler = (session, info) -> {
                acquiredSession.set(session);
                return new MdArtioSessionHandler(adapter);
            };
            final SessionExistsHandler existsHandler =
                    (lib, sid, lc, ls, ll, rc, rs, rl, ucp, lo) -> existingSessionId.set(sid);
            final LibraryConfiguration libCfg = new LibraryConfiguration()
                    .libraryAeronChannels(List.of("aeron:ipc"))
                    .sessionAcquireHandler(acquireHandler)
                    .sessionExistsHandler(existsHandler);
            libCfg.messageValidationStrategy(validation);
            libCfg.aeronContext().aeronDirectoryName(driver.mediaDriver().aeronDirectoryName());
            library = FixLibrary.connect(libCfg);

            final FixLibrary lib = library;
            pollThread = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted() && !lib.isClosed()) {
                    final int work = lib.poll(10);
                    if (work == 0) {
                        LockSupport.parkNanos(1_000_000L);
                    }
                }
            }, "md-prod-library-poller");
            pollThread.setDaemon(true);
            pollThread.start();
            awaitLibraryConnected(library, Duration.ofSeconds(5));

            acceptor.start();

            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port),
                        (int) Duration.ofSeconds(5).toMillis());
                socket.setSoTimeout(50);
                final OutputStream out = socket.getOutputStream();

                out.write(buildLogonFrame());
                out.flush();
                awaitNonNull(existingSessionId, Duration.ofSeconds(10));

                final Reply<SessionReplyStatus> reply = library.requestSession(
                        existingSessionId.get(),
                        FixLibrary.NO_MESSAGE_REPLAY,
                        FixLibrary.NO_MESSAGE_REPLAY,
                        Duration.ofSeconds(5).toMillis());
                awaitReplyDone(reply, Duration.ofSeconds(5));
                assertThat(reply.hasCompleted()).isTrue();
                assertThat(reply.resultIfPresent()).isEqualTo(SessionReplyStatus.OK);
                awaitNonNull(acquiredSession, Duration.ofSeconds(3));

                out.write(buildMarketDataRequestFrame(2, "MDR-001", SYMBOL, '1', '0'));
                out.flush();

                final String snapshot = readForSnapshot(socket, Duration.ofSeconds(15));
                assertThat(snapshot).as("35=W received").contains("35=W");
                assertThat(snapshot).contains("55=" + SYMBOL);
                assertThat(snapshot).contains("262=MDR-001");
            }
        } finally {
            acceptor.stop();
            if (pollThread != null) {
                pollThread.interrupt();
                pollThread.join(2_000L);
            }
            if (library != null) {
                library.close();
            }
            if (engine != null) {
                engine.close();
            }
            if (driver != null) {
                driver.close();
            }
        }
    }

    // ------------------------------------------------------------------
    // F-038 stack wiring helpers
    // ------------------------------------------------------------------

    private static F038Stack buildF038Stack(final DepthCacheStore depthCacheStore) {
        final Fix44StandardPlugin plugin = new Fix44StandardPlugin();
        final PluginManifest manifest = plugin.manifest();
        final MdFixPluginRegistry pluginRegistry =
                org.mockito.Mockito.mock(MdFixPluginRegistry.class);
        org.mockito.Mockito.when(pluginRegistry.pluginAtIndex(0)).thenReturn(plugin);
        org.mockito.Mockito.when(pluginRegistry.pluginIndex("fix.4.4.standard")).thenReturn(0);
        org.mockito.Mockito.when(pluginRegistry.loadedManifests()).thenReturn(List.of(manifest));

        final MdFixSubscriptionRegistry subscriptions = new MdFixSubscriptionRegistry();
        final MdFixSubscriber subscriber = new MdFixSubscriber(
                pluginRegistry, subscriptions,
                senderCompId -> Optional.of("fix.4.4.standard"));

        // Break the construction cycle (dispatcher → writerPool → bridge →
        // dispatcher) with a forwarding resolver — production Spring wiring
        // does the same via @Lazy on MdFixAcceptorBridge in
        // MdArtioLibraryConfiguration#mdArtioFixWriterPool.
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        final AtomicReference<ArtioSessionResolver> resolverRef = new AtomicReference<>();
        final ArtioSessionResolver lazyResolver = sub -> {
            final ArtioSessionResolver r = resolverRef.get();
            return r != null ? r.resolve(sub) : null;
        };
        final MdArtioFixWriterPool writerPool = MdArtioFixWriterPool.create(
                1, 256, 256, lazyResolver, metrics, 4096, LockedArtioFrameSender.INSTANCE);
        final MdFixEventDispatcher dispatcher = new MdFixEventDispatcher(
                pluginRegistry, subscriptions, writerPool);
        final MdFixAcceptorBridge bridge = new MdFixAcceptorBridge(
                dispatcher, subscriber, depthCacheStore);
        resolverRef.set(bridge.artioSessionResolver());
        return new F038Stack(bridge, writerPool);
    }

    private static DepthCacheStore newDepthCacheStore() {
        final DepthCacheStore store = new DepthCacheStore(4);
        final DepthCacheEntry entry =
                new DepthCacheEntry(10, SYMBOL, EnumSet.of(FieldGroup.DEPTH));
        entry.updateFromBookChanged(new FixedBookChanged(0, SYMBOL));
        store.register(0, entry);
        return store;
    }

    private record F038Stack(MdFixAcceptorBridge bridge, MdArtioFixWriterPool writerPool) { }

    /// Minimal [BookChanged] with one bid and one ask level — enough for
    /// `Fix44StandardPlugin` to render a non-empty 35=W body.
    private record FixedBookChanged(int instrumentId, String symbol) implements BookChanged {
        @Override public int bidLevelCount() { return 1; }
        @Override public int askLevelCount() { return 1; }
        @Override public long bidPrice(final int level) { return 1_000_000L; }
        @Override public long bidQuantity(final int level) { return 100L; }
        @Override public long askPrice(final int level) { return 1_010_000L; }
        @Override public long askQuantity(final int level) { return 200L; }
        @Override public long sequenceNumber() { return 1L; }
    }

    // ------------------------------------------------------------------
    // Lease helper
    // ------------------------------------------------------------------

    private static final class HeldLeaseManager implements LeaseManager {
        @Override public long tryAcquire() { return 1L; }
        @Override public void heartbeat(final long fencingToken) { }
        @Override public void release(final long fencingToken) { }
        @Override public boolean isHeld() { return true; }
        @Override public long currentFencingToken() { return 1L; }
    }

    // ------------------------------------------------------------------
    // TCP + FIX framing helpers
    // ------------------------------------------------------------------

    private static int allocateEphemeralPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static void awaitLibraryConnected(final FixLibrary library, final Duration timeout) {
        final long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (!library.isConnected() && System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(20_000_000L);
        }
        assertThat(library.isConnected()).as("library connect within %s", timeout).isTrue();
    }

    private static <T> void awaitNonNull(final AtomicReference<T> ref, final Duration timeout) {
        final long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (ref.get() == null && System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(20_000_000L);
        }
        assertThat(ref.get()).as("ref populated within %s", timeout).isNotNull();
    }

    private static void awaitReplyDone(final Reply<?> reply, final Duration timeout) {
        final long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (!reply.hasCompleted() && !reply.hasErrored() && !reply.hasTimedOut()
                && System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(20_000_000L);
        }
    }

    /// Reads from the socket until a 35=W message appears (or the timeout
    /// elapses). Returns the accumulated bytes seen so far.
    private static String readForSnapshot(final Socket socket, final Duration timeout)
            throws IOException {
        final StringBuilder sb = new StringBuilder();
        final long deadline = System.currentTimeMillis() + timeout.toMillis();
        final byte[] buf = new byte[2048];
        final InputStream in = socket.getInputStream();
        while (System.currentTimeMillis() < deadline) {
            try {
                final int n = in.read(buf);
                if (n > 0) {
                    sb.append(new String(buf, 0, n, StandardCharsets.US_ASCII));
                    if (sb.indexOf("35=W") >= 0) {
                        return sb.toString().replace(SOH, '|');
                    }
                }
            } catch (final java.net.SocketTimeoutException ignored) {
                // poll again until deadline
            }
            LockSupport.parkNanos(20_000_000L);
        }
        return sb.toString().replace(SOH, '|');
    }

    private static byte[] buildLogonFrame() {
        final String sendingTime = SENDING_TIME_FMT.format(Instant.now());
        final String body =
                "35=A" + SOH
                + "34=1" + SOH
                + "49=" + INITIATOR_ID + SOH
                + "56=" + ACCEPTOR_ID + SOH
                + "52=" + sendingTime + SOH
                + "98=0" + SOH
                + "108=30" + SOH
                + "141=Y" + SOH;
        return wrapWithHeaderAndChecksum(body);
    }

    private static byte[] buildMarketDataRequestFrame(final int seqNum, final String mdReqId,
                                                       final String symbol, final char subType,
                                                       final char mdUpdateType) {
        final String sendingTime = SENDING_TIME_FMT.format(Instant.now());
        final String body =
                "35=V" + SOH
                + "34=" + seqNum + SOH
                + "49=" + INITIATOR_ID + SOH
                + "56=" + ACCEPTOR_ID + SOH
                + "52=" + sendingTime + SOH
                + "262=" + mdReqId + SOH
                + "263=" + subType + SOH
                + "264=10" + SOH
                + "265=" + mdUpdateType + SOH
                + "267=1" + SOH
                + "269=0" + SOH
                + "146=1" + SOH
                + "55=" + symbol + SOH;
        return wrapWithHeaderAndChecksum(body);
    }

    private static byte[] wrapWithHeaderAndChecksum(final String body) {
        final String beginAndLen = "8=FIX.4.4" + SOH + "9=" + body.length() + SOH;
        final String unchecked = beginAndLen + body;
        final int checksum = computeChecksum(unchecked.getBytes(StandardCharsets.US_ASCII));
        final String frame = unchecked + "10=" + String.format("%03d", checksum) + SOH;
        return frame.getBytes(StandardCharsets.US_ASCII);
    }

    private static int computeChecksum(final byte[] frameBytes) {
        int sum = 0;
        for (final byte b : frameBytes) {
            sum += b & 0xFF;
        }
        return sum & 0xFF;
    }
}
