package com.soliscode.market.app.config;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.LibraryConnectHandler;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionExistsHandler;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;

/// T-0129 slice 4b — session-layer Artio infrastructure for the OE role.
///
/// Provisions the `FixEngine` + `FixLibrary` + `LibraryPoller` triple for
/// the Order Entry FIX acceptor. RFQ traffic flows over the same OE port
/// in the venue's current production topology (35=R / 35=S / 35=Z / 35=AJ
/// are accepted on the OE engine and demuxed by
/// [com.soliscode.market.session.ArtioMarketAcceptor#onMessage]).
///
/// **Admin / Drop Copy / dedicated RFQ engines.** The slice-3 design
/// envisioned per-role engines for Admin / DC / RFQ on dedicated ports.
/// Those are out of scope for slice 4b — production today has no Admin
/// FIX or Drop Copy FIX wiring at all (Admin is REST-only;
/// Drop Copy in the current topology rides the OE feedback path). When
/// those roles get production wiring (T-0130 / T-0131), this
/// configuration extends to add per-role engine beans.
///
/// **Shim retirement.** The `@ConditionalOnProperty` gate that the
/// slice-3 sibling carried has been removed: under the `session-active`
/// profile this is the only acceptor path. The legacy QFJ-side
/// `OrderEntryFIXAcceptor` bean is no longer registered in
/// `SessionConfiguration`.
@Configuration
@Profile("session-active")
public class SessionArtioLibraryConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(SessionArtioLibraryConfiguration.class);

    // T-0129 slice 4c2b — distinct Aeron stream IDs for the OE engine + library.
    // Multiple FixEngines in the same JVM share a single Media Driver and must
    // use disjoint stream IDs or they cross-talk. Default Artio streams are
    // 1/2 (used by the MD engine). The F-037 SBE control plane uses 11/12
    // (see MdSbeConfiguration). OE gets 13/14.
    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final int DC_INBOUND_STREAM_ID  = 15;
    private static final int DC_OUTBOUND_STREAM_ID = 16;

    /// Creates the configuration class. Bean methods do the actual wiring.
    public SessionArtioLibraryConfiguration() { }

    // -------------------------------------------------------------------
    // Order Entry (OE)
    // -------------------------------------------------------------------

    /// Per-role Artio `FixEngine` bound to the OE port.
    ///
    /// @param properties Artio properties tree
    /// @param authStrategy OE authentication strategy bean
    /// @param tempArtifacts registry for on-close cleanup of engine temp files (T-0155)
    /// @return launched FixEngine
    @Bean(destroyMethod = "close")
    public FixEngine artioOeEngine(final ArtioProperties properties,
                                    final OrderEntryProperties orderEntry,
                                    final OrderEntryAuthenticationStrategy authStrategy,
                                    final @Autowired(required = false) MediaDriver mediaDriver,
                                    final ArtioTempArtifacts tempArtifacts) {
        // Bind the OE engine to the embedded driver's aeronDirectory when present
        // (shared with the MD engine — multiple FixEngines may share a single Media
        // Driver per the F-038 setup pattern). Falls back to the configured value
        // for external-driver deployments.
        final String aeronDir = mediaDriver != null
                ? mediaDriver.aeronDirectoryName()
                : properties.aeronDirectory();
        // T-0129 slice 4c2 — OE port comes from the legacy `market.order-entry.port`
        // property (the test infrastructure sets it via SharedPortAllocator), not
        // from `market.artio.session.order-entry-port`. Mirrors the MD engine pattern
        // in ArtioInfrastructureConfiguration which reads `market.market-data.port`.
        final int oePort = orderEntry.port() > 0
                ? orderEntry.port()
                : properties.session().orderEntryPort();
        return launchEngine("oe", properties.engine().acceptorBindHost(),
                oePort, aeronDir, authStrategy,
                OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, tempArtifacts);
    }

    // -------------------------------------------------------------------
    // Drop Copy (DC) — T-0129 slice 4c2f
    // -------------------------------------------------------------------

    /// Per-role Artio `FixEngine` bound to the drop-copy port. Conditional
    /// on `market.drop-copy.enabled=true` so deployments without DC don't
    /// pay the engine startup cost. Uses the same `OrderEntryAuthenticationStrategy`
    /// as OE — DC sessions go through the same `PasswordAuthenticator`.
    @Bean(name = "artioDcEngine", destroyMethod = "close")
    @ConditionalOnProperty(
            name = "market.drop-copy.enabled", havingValue = "true")
    public FixEngine artioDcEngine(final ArtioProperties properties,
                                    final DropCopyProperties dropCopy,
                                    final OrderEntryAuthenticationStrategy authStrategy,
                                    final @Autowired(required = false) MediaDriver mediaDriver,
                                    final ArtioTempArtifacts tempArtifacts) {
        final String aeronDir = mediaDriver != null
                ? mediaDriver.aeronDirectoryName()
                : properties.aeronDirectory();
        final int dcPort = dropCopy.port() > 0
                ? dropCopy.port()
                : properties.session().dropCopyPort();
        return launchEngine("dc", properties.engine().acceptorBindHost(),
                dcPort, aeronDir, authStrategy,
                DC_INBOUND_STREAM_ID, DC_OUTBOUND_STREAM_ID, tempArtifacts);
    }

    /// DC `FixLibrary` connected to the DC engine over `aeron:ipc`. Sessions
    /// flow through the same `ArtioMarketAcceptor` singleton — its
    /// `onSessionAcquired → registerSession` DC branch registers DC sessions
    /// with `DropCopyDispatcher`.
    @Bean(name = "artioDcLibrary", destroyMethod = "close")
    @ConditionalOnProperty(
            name = "market.drop-copy.enabled", havingValue = "true")
    public FixLibrary artioDcLibrary(
            @Qualifier("artioDcEngine") final FixEngine engine,
            @Qualifier("artioOeSessionAcquireHandler") final SessionAcquireHandler acquireHandler,
            @Qualifier("artioMarketAcceptor") final ArtioMarketAcceptor acceptor) {
        return connectLibrary("dc", engine, acquireHandler, acceptor,
                DC_INBOUND_STREAM_ID, DC_OUTBOUND_STREAM_ID);
    }

    /// Background poll thread driving the DC library.
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnProperty(
            name = "market.drop-copy.enabled", havingValue = "true")
    public MdArtioLibraryConfiguration.LibraryPoller artioDcLibraryPoller(
            @Qualifier("artioDcLibrary") final FixLibrary library,
            final ArtioProperties properties) {
        return new MdArtioLibraryConfiguration.LibraryPoller(library, properties.session().libraryPollIdleMs());
    }

    /// OE `FixLibrary` connected to the OE engine over `aeron:ipc`.
    ///
    /// @param engine OE engine (must be created first)
    /// @param acquireHandler OE session-acquire handler (`ArtioMarketAcceptor`)
    /// @param acceptor OE acceptor — used by the SessionExistsHandler to mark
    ///                 displaced sessions when an authenticated re-logon
    ///                 arrives for an existing composite key
    /// @return connected library
    @Bean(destroyMethod = "close")
    public FixLibrary artioOeLibrary(
            @Qualifier("artioOeEngine") final FixEngine engine,
            @Qualifier("artioOeSessionAcquireHandler") final SessionAcquireHandler acquireHandler,
            @Qualifier("artioMarketAcceptor") final ArtioMarketAcceptor acceptor) {
        return connectLibrary("oe", engine, acquireHandler, acceptor);
    }

    /// Background poll thread driving the OE library.
    ///
    /// @param library OE library
    /// @param properties properties tree (idle-park duration source)
    /// @return started poller
    @Bean(initMethod = "start", destroyMethod = "stop")
    public MdArtioLibraryConfiguration.LibraryPoller artioOeLibraryPoller(
            @Qualifier("artioOeLibrary") final FixLibrary library,
            final ArtioProperties properties) {
        return new MdArtioLibraryConfiguration.LibraryPoller(library, properties.session().libraryPollIdleMs());
    }

    /// T-0155: binds the OE engine's acceptor port once the OE library is
    /// connected. Depends on the poller bean so library polling (which
    /// drives the connect handshake) is already running when this bean
    /// initialises; created last in the chain, so clients can only log on
    /// after the library owns the session plumbing.
    ///
    /// @param engine OE engine (launched unbound)
    /// @param library OE library
    /// @param poller OE library poller (dependency orders this bean after it)
    /// @return the binder
    @Bean(initMethod = "bindWhenLibraryConnected")
    public EngineBinder artioOeEngineBinder(
            @Qualifier("artioOeEngine") final FixEngine engine,
            @Qualifier("artioOeLibrary") final FixLibrary library,
            @Qualifier("artioOeLibraryPoller") final MdArtioLibraryConfiguration.LibraryPoller poller) {
        return new EngineBinder("oe", engine, library);
    }

    /// T-0155: DC equivalent of [#artioOeEngineBinder].
    ///
    /// @param engine DC engine (launched unbound)
    /// @param library DC library
    /// @param poller DC library poller (dependency orders this bean after it)
    /// @return the binder
    @Bean(initMethod = "bindWhenLibraryConnected")
    @ConditionalOnProperty(
            name = "market.drop-copy.enabled", havingValue = "true")
    public EngineBinder artioDcEngineBinder(
            @Qualifier("artioDcEngine") final FixEngine engine,
            @Qualifier("artioDcLibrary") final FixLibrary library,
            @Qualifier("artioDcLibraryPoller") final MdArtioLibraryConfiguration.LibraryPoller poller) {
        return new EngineBinder("dc", engine, library);
    }

    /// T-0155: defers an engine's acceptor-port bind until its library is
    /// connected. Engines launch with `bindAtStartup(false)`; without this
    /// ordering, a client could complete a FIX logon while the session was
    /// still engine-managed, and any business message sent in that window
    /// was unrecoverably dropped (no inbound archive to replay from —
    /// ADR-032 defers Aeron Archive to T-0123).
    public static final class EngineBinder {

        private static final long CONNECT_TIMEOUT_MS = 10_000L;

        private final String roleTag;
        private final FixEngine engine;
        private final FixLibrary library;

        EngineBinder(final String roleTagArg, final FixEngine engineArg, final FixLibrary libraryArg) {
            this.roleTag = roleTagArg;
            this.engine = engineArg;
            this.library = libraryArg;
        }

        /// Waits for the library-engine handshake to complete (driven by
        /// the already-running poller thread), then binds the acceptor
        /// port. Fails the context if the library never connects — an
        /// unbound engine would otherwise hang every client logon.
        public void bindWhenLibraryConnected() {
            final long deadlineNs = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT_MS);
            while (!library.isConnected()) {
                if (System.nanoTime() > deadlineNs) {
                    throw new IllegalStateException(
                            "Artio[" + roleTag + "] library did not connect within "
                                    + CONNECT_TIMEOUT_MS + " ms; acceptor port left unbound");
                }
                LockSupport.parkNanos(1_000_000L);
            }
            engine.bind();
            LOG.info("Session-layer Artio[{}] acceptor port bound (library connected)", roleTag);
        }
    }

    // -------------------------------------------------------------------
    // shared helpers
    // -------------------------------------------------------------------

    private static FixEngine launchEngine(final String roleTag, final String bindHost, final int port,
                                          final String aeronDirectory,
                                          final OrderEntryAuthenticationStrategy authStrategy,
                                          final int inboundStreamId, final int outboundStreamId,
                                          final ArtioTempArtifacts tempArtifacts) {
        final Path logDir = tempArtifacts.register(uniqueLogDir(roleTag));
        logDir.toFile().mkdirs();
        // T-0129 slice 4c2c — per-engine monitoring file. Multiple Artio
        // engines in one JVM collide on the default `monitoring` filename
        // inside their shared logFileDir; the SBE control-plane engine
        // configures the same monitoring path explicitly (see
        // MdSbeConfiguration.controlPlaneMonitoringFile). Without this
        // override, the second-launched engine silently fails to connect
        // its library — sessionExists fires but onSessionAcquired never does.
        final String monitoringFile = tempArtifacts.register(new File(
                System.getProperty("java.io.tmpdir", "/tmp"),
                "artio-engine-" + roleTag + "-" + UUID.randomUUID() + "-monitoring")
                .getAbsolutePath());

        EngineConfiguration cfg = new EngineConfiguration()
                .libraryAeronChannel("aeron:ipc")
                .logFileDir(logDir.toString())
                .deleteLogFileDirOnStart(true)
                .logInboundMessages(false)
                .logOutboundMessages(false)
                .lookupDefaultAcceptorfixDictionary(true)
                .messageValidationStrategy(MessageValidationStrategy.none())
                .printStartupWarnings(false)
                .authenticationStrategy(authStrategy)
                .monitoringFile(monitoringFile)
                .inboundLibraryStream(inboundStreamId)
                .outboundLibraryStream(outboundStreamId)
                // T-0155: do NOT accept TCP connections yet. The port is
                // bound by EngineBinder once the FixLibrary is connected,
                // closing the logon-vs-library-handshake race in which a
                // client's first business message reached an engine-managed
                // session and was unrecoverably dropped (no inbound archive
                // to replay it from — see the SessionExistsHandler note).
                .bindAtStartup(false)
                .bindTo(bindHost, port);

        if (!aeronDirectory.isBlank()) {
            cfg.aeronContext().aeronDirectoryName(aeronDirectory);
        }

        FixEngine engine = FixEngine.launch(cfg);
        LOG.info("Session-layer Artio FixEngine[{}] launched: {}:{} logFileDir={}",
                roleTag, bindHost, port, logDir);
        return engine;
    }

    private static FixLibrary connectLibrary(final String roleTag, final FixEngine engine,
                                              final SessionAcquireHandler acquireHandler,
                                              final @Nullable ArtioMarketAcceptor displacementSink) {
        return connectLibrary(roleTag, engine, acquireHandler, displacementSink,
                OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
    }

    private static FixLibrary connectLibrary(final String roleTag, final FixEngine engine,
                                              final SessionAcquireHandler acquireHandler,
                                              final @Nullable ArtioMarketAcceptor displacementSink,
                                              final int inboundStreamId, final int outboundStreamId) {
        final FixLibrary[] libRef = new FixLibrary[1];
        SessionExistsHandler existsHandler = (lib, sessionId, localCompId, localSubId, localLocId,
                                              remoteCompId, remoteSubId, remoteLocId,
                                              logonReceivedSequenceNumber, logonSequenceIndex) -> {
            LOG.info("Session-layer Artio[{}] session exists at engine: id={} {}->{}",
                    roleTag, sessionId, localCompId, remoteCompId);
            // T-0129 slice 4c1 — displacement detection. When a re-logon
            // arrives for a composite key that already has a live session
            // in the acceptor's map, mark the existing one displaced so
            // its impending onDisconnect skips cancel-on-disconnect (parity
            // with QFJ ForceLogoutIoFilter behaviour).
            if (displacementSink != null) {
                String compositeKey = "FIX.4.4:" + localCompId + "->" + remoteCompId;
                if (displacementSink.sessionFor(compositeKey) != null) {
                    displacementSink.markDisplacement(compositeKey);
                    LOG.info("Session-layer Artio[{}] marked displaced: {}", roleTag, compositeKey);
                }
            }
            FixLibrary current = libRef[0];
            if (current != null) {
                // T-0155: NO_MESSAGE_REPLAY is the only viable option here.
                // Messages the engine receives between FIX logon completion
                // and library acquisition cannot be replayed because the
                // engines run with logInboundMessages(false) (no Aeron
                // Archive until T-0123 / ADR-032) — there is no record to
                // replay from; a replay request is a silent no-op. The gap
                // is instead PREVENTED structurally: engines launch with
                // bindAtStartup(false) and only bind their acceptor port
                // after this library is connected (see EngineBinder), so a
                // client logon can never race the library-engine handshake.
                current.requestSession(
                        sessionId,
                        FixLibrary.NO_MESSAGE_REPLAY,
                        FixLibrary.NO_MESSAGE_REPLAY,
                        5_000L);
            }
        };
        LibraryConfiguration cfg = new LibraryConfiguration()
                .sessionAcquireHandler(acquireHandler)
                .sessionExistsHandler(existsHandler)
                .libraryAeronChannels(List.of("aeron:ipc"));
        cfg.inboundLibraryStream(inboundStreamId);
        cfg.outboundLibraryStream(outboundStreamId);
        cfg
                .libraryConnectHandler(new LibraryConnectHandler() {
                    @Override
                    public void onConnect(final FixLibrary library) {
                        LOG.info("Session-layer Artio[{}] FixLibrary connected: libraryId={}",
                                roleTag, library.libraryId());
                    }

                    @Override
                    public void onDisconnect(final FixLibrary library) {
                        LOG.info("Session-layer Artio[{}] FixLibrary disconnected: libraryId={}",
                                roleTag, library.libraryId());
                    }
                });
        cfg.aeronContext().aeronDirectoryName(engine.configuration().aeronContext().aeronDirectoryName());

        FixLibrary library = FixLibrary.connect(cfg);
        libRef[0] = library;
        LOG.info("Session-layer Artio[{}] FixLibrary launched: libraryId={}", roleTag, library.libraryId());
        return library;
    }

    private static Path uniqueLogDir(final String roleTag) {
        final String tmp = System.getProperty("java.io.tmpdir", "/tmp");
        return new File(tmp, "artio-session-" + roleTag + "-" + UUID.randomUUID()).toPath();
    }
}
