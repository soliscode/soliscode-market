package com.soliscode.market.app.config;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.LibraryConnectHandler;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionExistsHandler;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;

/// T-0129 Slice 3 — Session-layer Artio infrastructure (sibling to
/// [MdArtioLibraryConfiguration]).
///
/// Provisions per-role Artio `FixEngine` + `FixLibrary` pairs for the
/// session-layer FIX roles:
///   - Order Entry (OE) — accepts client order traffic
///   - Admin — accepts venue-operator admin sessions
///   - Drop Copy (DC) — fan-out of trade reports
///   - RFQ — quote workflow
///
/// Each role gets its own engine because Artio binds one engine to one
/// TCP port (empirical finding logged with T-0121). Per-role
/// `SessionAcquireHandler` beans are expected to be supplied by slice 4
/// of T-0129 (the atomic Spring bean flip that retires the QFJ
/// acceptor); the bean names are `artioOeSessionAcquireHandler`,
/// `artioAdminSessionAcquireHandler`, etc. — wired by name via
/// `@Qualifier`.
///
/// **Active only when `market.artio.session.enabled=true`.** Default is
/// `false` so adding this class to the classpath doesn't change the
/// venue's boot behaviour; slice 4 of T-0129 flips the property + adds
/// the handler beans atomically.
///
/// **Why a sibling configuration.** Mirrors the slice-1/2/3 pattern
/// from `session-coexistence-shim.md`: build new wiring beside the
/// existing QFJ path, never change live behaviour until slice 4. This
/// lets the master branch stay green through every intermediate commit.
@Configuration
@ConditionalOnProperty(name = "market.artio.session.enabled", havingValue = "true")
public class SessionArtioLibraryConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(SessionArtioLibraryConfiguration.class);

    /// Creates the configuration class. Bean methods do the actual wiring.
    public SessionArtioLibraryConfiguration() { }

    // -------------------------------------------------------------------
    // Order Entry (OE)
    // -------------------------------------------------------------------

    /// Per-role Artio `FixEngine` bound to the OE port.
    @Bean(destroyMethod = "close")
    public FixEngine artioOeEngine(final ArtioProperties properties) {
        return launchEngine("oe", properties.engine().acceptorBindHost(),
                properties.session().orderEntryPort(), properties.aeronDirectory());
    }

    /// OE `FixLibrary` connected to the OE engine over `aeron:ipc`.
    @Bean(destroyMethod = "close")
    public FixLibrary artioOeLibrary(
            @Qualifier("artioOeEngine") final FixEngine engine,
            @Qualifier("artioOeSessionAcquireHandler") final SessionAcquireHandler acquireHandler) {
        return connectLibrary("oe", engine, acquireHandler);
    }

    /// Background poll thread driving the OE library.
    @Bean(initMethod = "start", destroyMethod = "stop")
    public MdArtioLibraryConfiguration.LibraryPoller artioOeLibraryPoller(
            @Qualifier("artioOeLibrary") final FixLibrary library,
            final ArtioProperties properties) {
        return new MdArtioLibraryConfiguration.LibraryPoller(library, properties.session().libraryPollIdleMs());
    }

    // -------------------------------------------------------------------
    // Admin
    // -------------------------------------------------------------------

    /// Per-role Artio `FixEngine` bound to the Admin port.
    @Bean(destroyMethod = "close")
    public FixEngine artioAdminEngine(final ArtioProperties properties) {
        return launchEngine("admin", properties.engine().acceptorBindHost(),
                properties.session().adminPort(), properties.aeronDirectory());
    }

    /// Admin `FixLibrary`.
    @Bean(destroyMethod = "close")
    public FixLibrary artioAdminLibrary(
            @Qualifier("artioAdminEngine") final FixEngine engine,
            @Qualifier("artioAdminSessionAcquireHandler") final SessionAcquireHandler acquireHandler) {
        return connectLibrary("admin", engine, acquireHandler);
    }

    /// Background poll thread driving the Admin library.
    @Bean(initMethod = "start", destroyMethod = "stop")
    public MdArtioLibraryConfiguration.LibraryPoller artioAdminLibraryPoller(
            @Qualifier("artioAdminLibrary") final FixLibrary library,
            final ArtioProperties properties) {
        return new MdArtioLibraryConfiguration.LibraryPoller(library, properties.session().libraryPollIdleMs());
    }

    // -------------------------------------------------------------------
    // Drop Copy (DC)
    // -------------------------------------------------------------------

    /// Per-role Artio `FixEngine` bound to the DC port.
    @Bean(destroyMethod = "close")
    public FixEngine artioDcEngine(final ArtioProperties properties) {
        return launchEngine("dc", properties.engine().acceptorBindHost(),
                properties.session().dropCopyPort(), properties.aeronDirectory());
    }

    /// DC `FixLibrary`.
    @Bean(destroyMethod = "close")
    public FixLibrary artioDcLibrary(
            @Qualifier("artioDcEngine") final FixEngine engine,
            @Qualifier("artioDcSessionAcquireHandler") final SessionAcquireHandler acquireHandler) {
        return connectLibrary("dc", engine, acquireHandler);
    }

    /// Background poll thread driving the DC library.
    @Bean(initMethod = "start", destroyMethod = "stop")
    public MdArtioLibraryConfiguration.LibraryPoller artioDcLibraryPoller(
            @Qualifier("artioDcLibrary") final FixLibrary library,
            final ArtioProperties properties) {
        return new MdArtioLibraryConfiguration.LibraryPoller(library, properties.session().libraryPollIdleMs());
    }

    // -------------------------------------------------------------------
    // RFQ
    // -------------------------------------------------------------------

    /// Per-role Artio `FixEngine` bound to the RFQ port.
    @Bean(destroyMethod = "close")
    public FixEngine artioRfqEngine(final ArtioProperties properties) {
        return launchEngine("rfq", properties.engine().acceptorBindHost(),
                properties.session().rfqPort(), properties.aeronDirectory());
    }

    /// RFQ `FixLibrary`.
    @Bean(destroyMethod = "close")
    public FixLibrary artioRfqLibrary(
            @Qualifier("artioRfqEngine") final FixEngine engine,
            @Qualifier("artioRfqSessionAcquireHandler") final SessionAcquireHandler acquireHandler) {
        return connectLibrary("rfq", engine, acquireHandler);
    }

    /// Background poll thread driving the RFQ library.
    @Bean(initMethod = "start", destroyMethod = "stop")
    public MdArtioLibraryConfiguration.LibraryPoller artioRfqLibraryPoller(
            @Qualifier("artioRfqLibrary") final FixLibrary library,
            final ArtioProperties properties) {
        return new MdArtioLibraryConfiguration.LibraryPoller(library, properties.session().libraryPollIdleMs());
    }

    // -------------------------------------------------------------------
    // shared helpers
    // -------------------------------------------------------------------

    private static FixEngine launchEngine(final String roleTag, final String bindHost, final int port,
                                          final String aeronDirectory) {
        final Path logDir = uniqueLogDir(roleTag);
        logDir.toFile().mkdirs();

        EngineConfiguration cfg = new EngineConfiguration()
                .libraryAeronChannel("aeron:ipc")
                .logFileDir(logDir.toString())
                .deleteLogFileDirOnStart(true)
                .logInboundMessages(false)
                .logOutboundMessages(false)
                .lookupDefaultAcceptorfixDictionary(true)
                .messageValidationStrategy(MessageValidationStrategy.none())
                .printStartupWarnings(false)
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
                                              final SessionAcquireHandler acquireHandler) {
        final FixLibrary[] libRef = new FixLibrary[1];
        SessionExistsHandler existsHandler = (lib, sessionId, localCompId, localSubId, localLocId,
                                              remoteCompId, remoteSubId, remoteLocId,
                                              usernamePassword, logonReceivedSequenceNumber) -> {
            LOG.info("Session-layer Artio[{}] session exists at engine: id={} {}->{}",
                    roleTag, sessionId, localCompId, remoteCompId);
            FixLibrary current = libRef[0];
            if (current != null) {
                current.requestSession(
                        sessionId,
                        FixLibrary.NO_MESSAGE_REPLAY,
                        FixLibrary.NO_MESSAGE_REPLAY,
                        5_000L);
            }
        };
        LibraryConfiguration cfg = new LibraryConfiguration()
                .libraryAeronChannels(List.of("aeron:ipc"))
                .sessionAcquireHandler(acquireHandler)
                .sessionExistsHandler(existsHandler)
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
