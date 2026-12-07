/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.LongConsumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.DailySequenceReset;
import com.soliscode.market.session.OfflineSessions;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.SequenceResets;
import com.soliscode.market.session.SessionOutboundWriter;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixp.FixpAcceptor;

import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.CommonConfiguration;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.fixt.FixDictionaryImpl;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.LibraryConnectHandler;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionExistsHandler;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.validation.AuthenticationStrategy;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;
import uk.co.real_logic.artio.validation.PersistenceLevel;
import uk.co.real_logic.artio.validation.SessionPersistenceStrategy;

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
@Import(AeronClientGuardConfiguration.class)
@Profile("session-active")
public class SessionArtioLibraryConfiguration {

    /// The drop-copy engine's and library's Aeron streams (T-0606: the drop-copy role's too).
    static final int DC_INBOUND_STREAM_ID  = 15;
    /// The drop-copy engine's and library's outbound stream.
    static final int DC_OUTBOUND_STREAM_ID = 16;

    private static final Logger LOG = LoggerFactory.getLogger(SessionArtioLibraryConfiguration.class);

    // T-0129 slice 4c2b — distinct Aeron stream IDs for the OE engine + library.
    // Multiple FixEngines in the same JVM share a single Media Driver and must
    // use disjoint stream IDs or they cross-talk. Default Artio streams are
    // 1/2 (used by the MD engine). The F-037 SBE control plane uses 11/12
    // (see MdSbeConfiguration). OE gets 13/14.
    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// Creates the configuration class. Bean methods do the actual wiring.
    public SessionArtioLibraryConfiguration() { }

    // -------------------------------------------------------------------
    // Order Entry (OE)
    // -------------------------------------------------------------------

    /// Per-role Artio `FixEngine` bound to the OE port.
    ///
    /// @param properties Artio properties tree
    /// @param orderEntry order-entry properties (OE acceptor port)
    /// @param authStrategy OE authentication strategy bean
    /// @param oeSessionDialects T-0181: the order-entry sessions' dialects, which the engine's Logon
    ///        authentication checks after the password ([OrderEntryLogonAuthenticationStrategy]); built
    ///        here, in the processes that run order entry only
    /// @param sessionRegistry T-0182: the configured sessions: a drop-copy one is refused on this port
    /// @param mediaDriver embedded driver bean, or null when external
    /// @param tempArtifacts registry for on-close cleanup of engine temp files (T-0155)
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @param boundPorts where the acceptor's port is reported once bound (T-0270)
    /// @param sessionMode `ACTIVE` (the default) or `COLD_SPARE`
    /// @param environment whether `market.order-entry.port` is given (T-0270: `0` binds a free port)
    /// @param sessionStore where the engine keeps its sessions (T-0237)
    /// @param logonAuthenticationRef T-0513: is given the engine's Logon authentication
    /// @param slowConsumerBytes ADR 045: the bytes a client may leave unread before the engine
    ///     disconnects it (`market.artio.engine.slow-consumer.max-buffer-bytes`)
    /// @param slowConsumerTimeout ADR 045: how long a client may stay slow before the engine
    ///     disconnects it (`market.artio.engine.slow-consumer.timeout`)
    /// @param receiverBufferSize T-0355: the largest FIX message the engine reads
    ///     (`market.artio.engine.receiver-buffer-size`)
    /// @param sessionBufferSize T-0355: the largest FIX message a session sends
    ///     (`market.artio.engine.session-buffer-size`)
    /// @return launched FixEngine
    @Bean(destroyMethod = "")
    public FixEngine artioOeEngine(final ArtioProperties properties,
                                    final OrderEntryProperties orderEntry,
                                    final OrderEntryAuthenticationStrategy authStrategy,
                                    final OeSessionDialects oeSessionDialects,
                                    final SessionRegistry sessionRegistry,
                                    final @Autowired(required = false) MediaDriver mediaDriver,
                                    final ArtioTempArtifacts tempArtifacts,
                                    final AeronClientTerminationGuard guard,
                                    final BoundPorts boundPorts,
                                    final @Value("${market.session.mode:ACTIVE}") String sessionMode,
                                    final Environment environment,
                                    final OrderEntrySessionStore sessionStore,
                                    final OeLogonAuthenticationRef logonAuthenticationRef,
                                    final @Value("${market.artio.engine.slow-consumer.max-buffer-bytes:4194304}")
                                    int slowConsumerBytes,
                                    final @Value("${market.artio.engine.slow-consumer.timeout:30s}")
                                    Duration slowConsumerTimeout,
                                    final @Value("${market.artio.engine.receiver-buffer-size:16384}")
                                    int receiverBufferSize,
                                    final @Value("${market.artio.engine.session-buffer-size:16384}")
                                    int sessionBufferSize) {
        // Bind the OE engine to the embedded driver's aeronDirectory when present
        // (shared with the MD engine — multiple FixEngines may share a single Media
        // Driver per the F-038 setup pattern). Falls back to the configured value
        // for external-driver deployments.
        final String aeronDir = aeronDirectory(properties, mediaDriver);
        // T-0129 slice 4c2 — OE port comes from the legacy `market.order-entry.port`
        // property (the test infrastructure sets it via SharedPortAllocator), not
        // from `market.artio.session.order-entry-port`. Mirrors the MD engine pattern
        // in ArtioInfrastructureConfiguration which reads `market.market-data.port`.
        // T-0270: a port given as 0 binds a free port; only an absent key falls back.
        final int oePort = environment.containsProperty(BoundPorts.ORDER_ENTRY) || orderEntry.port() > 0
                ? orderEntry.port()
                : properties.session().orderEntryPort();
        boundPorts.planned(BoundPorts.ORDER_ENTRY, oePort);
        BoundPorts.requireReportable(BoundPorts.ORDER_ENTRY, oePort, !"COLD_SPARE".equalsIgnoreCase(sessionMode),
                "a cold-spare session process binds its order-entry acceptor only when it takes over");
        OrderEntryLogonAuthenticationStrategy logonAuthentication = new OrderEntryLogonAuthenticationStrategy(
                authStrategy, oeSessionDialects, dropCopySessions(sessionRegistry));
        logonAuthenticationRef.set(logonAuthentication);
        return launchEngine("oe", properties.engine().acceptorBindHost(),
                oePort, aeronDir, authStrategy,
                logonAuthentication,
                OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, tempArtifacts, guard,
                sessionStore,
                new SlowConsumerLimit(slowConsumerBytes, slowConsumerTimeout),
                new MessageBuffers(receiverBufferSize, sessionBufferSize), oeSessionDialects.setup(),
                boundPorts.listener(BoundPorts.ORDER_ENTRY));
    }

    /// T-0513: the holder of the order-entry engine's Logon authentication.
    ///
    /// @return the holder
    @Bean
    public OeLogonAuthenticationRef oeLogonAuthenticationRef() {
        return new OeLogonAuthenticationRef();
    }

    /// T-0237 — where the order-entry engine keeps its sessions ([OrderEntrySessionStore]):
    /// `market.persistence.session-path`, kept across restarts; otherwise working files. T-0513
    /// (ADR 056): a gateway on a matching cluster keeps them in working files whatever the setting
    /// says, since no session's numbers continue across its start.
    ///
    /// @param properties Artio properties tree (the driver's directory)
    /// @param mediaDriver embedded driver bean, or null when external
    /// @param tempArtifacts where working files go
    /// @param sessionPath `market.persistence.session-path`, or blank
    /// @param cluster the matching cluster channel, where the process is a client of one
    /// @return the store
    @Bean(destroyMethod = "close")
    public OrderEntrySessionStore orderEntrySessionStore(final ArtioProperties properties,
            final @Autowired(required = false) MediaDriver mediaDriver,
            final ArtioTempArtifacts tempArtifacts,
            final @Value("${market.persistence.session-path:}") String sessionPath,
            final ObjectProvider<MatchingChannelCluster> cluster) {
        final String aeronDir = aeronDirectory(properties, mediaDriver);
        return new OrderEntrySessionStore(storePath(sessionPath(sessionPath), cluster.getIfAvailable() != null),
                aeronDir, tempArtifacts);
    }

    /// T-0237 — the daily sequence resets ([SequenceResets]), kept beside the sessions; the
    /// authentication strategy decides with them whether a Logon at 1 continues its session.
    ///
    /// @param sessionStore where the sessions are kept
    /// @param authStrategy the order-entry authentication strategy
    /// @return the resets
    @Bean
    public SequenceResets orderEntrySequenceResets(final OrderEntrySessionStore sessionStore,
            final OrderEntryAuthenticationStrategy authStrategy) {
        SequenceResets resets = new SequenceResets(sessionStore.sequenceResetsFile());
        authStrategy.setSequenceResets(resets);
        return resets;
    }

    /// T-0237 — the sessions of logged-off participants, held offline so that their reports are kept
    /// for their resend request ([OfflineSessions]).
    ///
    /// @param library the order-entry library
    /// @param engine the order-entry engine
    /// @param sessions the session settings (the venue's CompID)
    /// @param acceptor the order-entry acceptor, which holds a session when its participant disconnects
    /// @param resets the daily sequence resets
    /// @param dialects T-0182: the participants' current dialects, so which of their sessions is current
    /// @return the holder
    @Bean
    public OfflineSessions offlineSessions(@Qualifier("artioOeLibrary") final FixLibrary library,
            @Qualifier("artioOeEngine") final FixEngine engine, final SessionsProperties sessions,
            @Qualifier("artioMarketAcceptor") final ArtioMarketAcceptor acceptor, final SequenceResets resets,
            final OeSessionDialects dialects) {
        OfflineSessions offline = new OfflineSessions(library, engine, acceptorCompId(sessions), dialects);
        acceptor.setOfflineSessions(offline, resets);
        return offline;
    }

    /// T-0237 — the order-entry sessions' numbers start again at 1 at each end of day
    /// ([DailySequenceReset]), when the `EOD_CUT` marker reaches the session layer.
    ///
    /// @param engine the order-entry engine
    /// @param sessions the session settings (the venue's CompID)
    /// @param acceptor the order-entry acceptor (the sessions logged on)
    /// @param offline the sessions held offline
    /// @param resets the daily sequence resets
    /// @param setup T-0182: how a session's version is read
    /// @return the reset
    @Bean
    public DailySequenceReset dailySequenceReset(@Qualifier("artioOeEngine") final FixEngine engine,
            final SessionsProperties sessions, @Qualifier("artioMarketAcceptor") final ArtioMarketAcceptor acceptor,
            final OfflineSessions offline, final SequenceResets resets, final OeSessionSetup setup) {
        return new DailySequenceReset(engine, acceptorCompId(sessions), acceptor::loggedOnSessions, offline, resets,
                setup);
    }

    static String acceptorCompId(final SessionsProperties sessions) {
        String compId = sessions.acceptorCompId();
        return compId != null ? compId : "MARKET";
    }

    /// T-0237: the directory the order-entry sessions are kept in across restarts, or `null` for
    /// working files. Only an explicit `market.persistence.session-path`: a directory derived from
    /// the other persistence paths would be shared by every session process given the same ones,
    /// and an archive is one process's.
    ///
    /// @param sessionPath `market.persistence.session-path`, or blank
    /// @return the directory, or `null`
    static @Nullable Path sessionPath(final String sessionPath) {
        return sessionPath.isBlank() ? null : Path.of(sessionPath).toAbsolutePath();
    }

    /// T-0513 (ADR 056): where a process keeps its order-entry sessions. A gateway on a matching
    /// cluster keeps nothing that is not made from a shard's log, and each of its starts resets its
    /// sessions: its store is working files, and a configured directory is not opened.
    ///
    /// @param configured `market.persistence.session-path` as a directory, or `null`
    /// @param onCluster whether the process is a client of a matching cluster
    /// @return the directory to keep the sessions in, or `null` for working files
    static @Nullable Path storePath(final @Nullable Path configured, final boolean onCluster) {
        if (onCluster && configured != null) {
            LOG.warn("market.persistence.session-path ({}) is not used on a matching cluster: every start of a "
                    + "gateway resets its sessions (ADR 056)", configured);
            return null;
        }
        return configured;
    }

    /// T-0182: whether the venue's CompID and a client's are a drop-copy session's, as configured now
    /// (sessions can be added while the venue runs).
    ///
    /// @param sessionRegistry the configured sessions
    /// @return the test
    static BiPredicate<String, String> dropCopySessions(final SessionRegistry sessionRegistry) {
        return (venueCompId, clientCompId) -> {
            SessionRegistry.SessionInfo info = sessionRegistry.get(venueCompId, clientCompId);
            return info != null && info.sessionType() == SessionRegistry.SessionType.DROP_COPY;
        };
    }

    static String aeronDirectory(final ArtioProperties properties, final @Nullable MediaDriver mediaDriver) {
        String dir = mediaDriver != null ? mediaDriver.aeronDirectoryName() : properties.aeronDirectory();
        return dir == null || dir.isBlank() ? CommonContext.getAeronDirectoryName() : dir;
    }

    // -------------------------------------------------------------------
    // Drop Copy (DC) — T-0129 slice 4c2f
    // -------------------------------------------------------------------

    /// Per-role Artio `FixEngine` bound to the drop-copy port. Conditional
    /// on `market.drop-copy.enabled=true` so deployments without DC don't
    /// pay the engine startup cost. Uses the same `OrderEntryAuthenticationStrategy`
    /// as OE — DC sessions go through the same `PasswordAuthenticator`.
    ///
    /// @param properties Artio properties tree
    /// @param dropCopy drop-copy properties (DC acceptor port)
    /// @param authStrategy authentication strategy bean (shared with OE)
    /// @param sessionRegistry the configured sessions: only a drop-copy one may log on here (T-0182)
    /// @param mediaDriver embedded driver bean, or null when external
    /// @param tempArtifacts registry for on-close cleanup of engine temp files (T-0155)
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @param boundPorts where the acceptor's port is reported once bound (T-0270)
    /// @param environment whether `market.drop-copy.port` is given (T-0270: `0` binds a free port)
    /// @return launched FixEngine
    @Bean(name = "artioDcEngine", destroyMethod = "")
    @ConditionalOnProperty(
            name = "market.drop-copy.enabled", havingValue = "true")
    public FixEngine artioDcEngine(final ArtioProperties properties,
                                    final DropCopyProperties dropCopy,
                                    final OrderEntryAuthenticationStrategy authStrategy,
                                    final SessionRegistry sessionRegistry,
                                    final @Autowired(required = false) MediaDriver mediaDriver,
                                    final ArtioTempArtifacts tempArtifacts,
                                    final AeronClientTerminationGuard guard,
                                    final BoundPorts boundPorts,
                                    final Environment environment) {
        final String aeronDir = aeronDirectory(properties, mediaDriver);
        final int dcPort = environment.containsProperty(BoundPorts.DROP_COPY) || dropCopy.port() > 0
                ? dropCopy.port()
                : properties.session().dropCopyPort();
        boundPorts.planned(BoundPorts.DROP_COPY, dcPort);
        return launchEngine("dc", properties.engine().acceptorBindHost(),
                dcPort, aeronDir, authStrategy,
                new DropCopyLogonAuthenticationStrategy(authStrategy, dropCopySessions(sessionRegistry)),
                DC_INBOUND_STREAM_ID, DC_OUTBOUND_STREAM_ID, tempArtifacts, guard, null, null, null, null,
                boundPorts.listener(BoundPorts.DROP_COPY));
    }

    /// DC `FixLibrary` connected to the DC engine over `aeron:ipc`. Sessions
    /// flow through the same `ArtioMarketAcceptor` singleton — its
    /// `onSessionAcquired → registerSession` DC branch registers DC sessions
    /// with `DropCopyDispatcher`.
    ///
    /// @param engine DC engine (must be created first)
    /// @param acquireHandler session-acquire handler (`ArtioMarketAcceptor`)
    /// @param acceptor OE acceptor singleton DC sessions register through
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @param tempArtifacts where the library's monitoring file goes, removed on close (T-0262)
    /// @return connected library
    @Bean(name = "artioDcLibrary", destroyMethod = "")
    @ConditionalOnProperty(
            name = "market.drop-copy.enabled", havingValue = "true")
    public FixLibrary artioDcLibrary(
            @Qualifier("artioDcEngine") final FixEngine engine,
            @Qualifier("artioOeSessionAcquireHandler") final SessionAcquireHandler acquireHandler,
            @Qualifier("artioMarketAcceptor") final ArtioMarketAcceptor acceptor,
            final AeronClientTerminationGuard guard,
            final ArtioTempArtifacts tempArtifacts) {
        return connectLibrary("dc", engine, acquireHandler, tempArtifacts,
                DC_INBOUND_STREAM_ID, DC_OUTBOUND_STREAM_ID, guard, null, null, null, null, null);
    }

    /// Background poll thread driving the DC library.
    ///
    /// @param library DC library
    /// @param properties properties tree (idle-park duration source)
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @return started poller
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnProperty(
            name = "market.drop-copy.enabled", havingValue = "true")
    public MdArtioLibraryConfiguration.LibraryPoller artioDcLibraryPoller(
            @Qualifier("artioDcLibrary") final FixLibrary library,
            final ArtioProperties properties,
            final AeronClientTerminationGuard guard) {
        return new MdArtioLibraryConfiguration.LibraryPoller(library, properties.session().libraryPollIdleMs())
                .guardedBy(guard, "dc-library");
    }

    /// OE `FixLibrary` connected to the OE engine over `aeron:ipc`.
    ///
    /// @param engine OE engine (must be created first)
    /// @param acquireHandler OE session-acquire handler (`ArtioMarketAcceptor`)
    /// @param acceptor OE acceptor — used by the SessionExistsHandler to mark
    ///                 displaced sessions when an authenticated re-logon
    ///                 arrives for an existing composite key
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @param tempArtifacts where the library's monitoring file goes, removed on close (T-0262)
    /// @param requests T-0456: the library's requests for the sessions the engine announces
    /// @param oeSessionDialects T-0182: the order-entry sessions' dialects, for the setup the engine has too
    /// @return connected library
    @Bean(destroyMethod = "")
    public FixLibrary artioOeLibrary(
            @Qualifier("artioOeEngine") final FixEngine engine,
            @Qualifier("artioOeSessionAcquireHandler") final SessionAcquireHandler acquireHandler,
            @Qualifier("artioMarketAcceptor") final ArtioMarketAcceptor acceptor,
            final AeronClientTerminationGuard guard,
            final ArtioTempArtifacts tempArtifacts,
            @Qualifier("artioOeSessionRequests") final LibrarySessionRequests requests,
            final OeSessionDialects oeSessionDialects) {
        FixLibrary library = connectLibrary("oe", engine, acquireHandler, tempArtifacts,
                OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, guard, requests, acceptor::libraryConnected,
                acceptor::sessionHandedBack, acceptor::orderEntryLibraryAcquiring, oeSessionDialects.setup());
        acceptor.receivedSequenceNumbers().library(library.libraryId());
        // T-0469: the venue's sends on the sessions wait while the engine may hold them.
        acceptor.takeoverGate().closedWhen(library::isClosed);
        SessionOutboundWriter.gate(library, acceptor.takeoverGate());
        return library;
    }

    /// T-0456: the order-entry library's requests for the sessions its engine announces: each is
    /// asked for with a replay from just after the last message taken, and the engine's answer is
    /// acted on ([LibrarySessionRequests]).
    ///
    /// @param acceptor OE acceptor, which records the last message taken on each session
    /// @return the requests
    @Bean
    public LibrarySessionRequests artioOeSessionRequests(
            @Qualifier("artioMarketAcceptor") final ArtioMarketAcceptor acceptor) {
        LibrarySessionRequests requests =
                new LibrarySessionRequests(acceptor.receivedSequenceNumbers(), acceptor::sessionAnnounced);
        // T-0469: a session the engine does not know is not waited for.
        requests.onUnknownSession(acceptor::sessionNotHandedBack);
        return requests;
    }

    /// Background poll thread driving the OE library. T-0375: after each poll it runs the
    /// message-rate throttle's duty cycle (Feature 027): queued messages are released or expire.
    ///
    /// @param library OE library
    /// @param properties properties tree (idle-park duration source)
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @param acceptor OE acceptor (the throttle's duty cycle)
    /// @param fixpAcceptor T-0439 (Feature 042 decision 3): the binary order-entry acceptor, polled after
    ///        the throttle's duty cycle on this thread, where it is enabled; the graceful finish waits for
    ///        the throttle's queue, and the order-context store keeps one mutator (ADR 050 §4)
    /// @param requests T-0456: the library's session requests, whose answers are acted on here
    /// @return started poller
    @Bean(initMethod = "start", destroyMethod = "stop")
    public MdArtioLibraryConfiguration.LibraryPoller artioOeLibraryPoller(
            @Qualifier("artioOeLibrary") final FixLibrary library,
            final ArtioProperties properties,
            final AeronClientTerminationGuard guard,
            @Qualifier("artioMarketAcceptor") final ArtioMarketAcceptor acceptor,
            final @Autowired(required = false) FixpAcceptor fixpAcceptor,
            @Qualifier("artioOeSessionRequests") final LibrarySessionRequests requests) {
        IntSupplier afterPoll = oeAfterPoll(acceptor, fixpAcceptor);
        return new MdArtioLibraryConfiguration.LibraryPoller(library, properties.session().libraryPollIdleMs(),
                () -> requests.poll(library) + afterPoll.getAsInt()).guardedBy(guard, "oe-library");
    }

    /// What the order-entry library poller runs after each poll: the throttle's duty cycle, then, where
    /// binary order entry is enabled, the FIXP acceptor's poll (T-0439). (The session requests' answers,
    /// T-0456, are acted on before these.)
    ///
    /// @param acceptor the FIX order-entry acceptor
    /// @param fixpAcceptor the FIXP acceptor, or `null`
    /// @return the work done
    static IntSupplier oeAfterPoll(final ArtioMarketAcceptor acceptor, final @Nullable FixpAcceptor fixpAcceptor) {
        return fixpAcceptor == null ? acceptor::throttleDutyCycle
                : () -> acceptor.throttleDutyCycle() + fixpAcceptor.poll();
    }

    /// T-0155: binds the OE engine's acceptor port once the OE library is
    /// connected. Depends on the poller bean so library polling (which
    /// drives the connect handshake) is already running when this bean
    /// initialises; created last in the chain, so clients can only log on
    /// after the library owns the session plumbing.
    ///
    /// T-0092: a cold-spare session process (`market.session.mode=COLD_SPARE`, Feature 036 §7)
    /// does not bind at start; its `SessionColdSpareController` binds when the orchestrator
    /// names its host active.
    ///
    /// @param engine OE engine (launched unbound)
    /// @param library OE library
    /// @param poller OE library poller (dependency orders this bean after it)
    /// @param sessionMode `ACTIVE` (the default) or `COLD_SPARE`
    /// @param offline the sessions held offline (T-0237): an active process holds every session its
    ///        engine knows before it binds, so that a report made before the participant logs on (an
    ///        expiry at recovery) is kept for it
    /// @param readBack the gateway's read-back, on a matching cluster (T-0513)
    /// @return the binder
    @Bean(initMethod = "bindAtStart")
    @DependsOn("orderContextRecovery") // T-0182: no session is held, nor the port opened, before its check
    public EngineBinder artioOeEngineBinder(
            @Qualifier("artioOeEngine") final FixEngine engine,
            @Qualifier("artioOeLibrary") final FixLibrary library,
            @Qualifier("artioOeLibraryPoller") final MdArtioLibraryConfiguration.LibraryPoller poller,
            final @Value("${market.session.mode:ACTIVE}") String sessionMode,
            final OfflineSessions offline,
            final ObjectProvider<GatewayReadBack> readBack) {
        boolean coldSpare = "COLD_SPARE".equalsIgnoreCase(sessionMode);
        if (!coldSpare) {
            awaitConnected(library);
            offline.holdKnown();
            // T-0513 (ADR 056, section 4): on a matching cluster the gateway reads its state back
            // before its acceptor is bound.
            readBack.ifAvailable(GatewayReadBack::run);
        }
        return new EngineBinder("oe", engine, library, coldSpare);
    }

    private static void awaitConnected(final FixLibrary library) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!library.isConnected() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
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

    /// The acceptor's address, bound only when [EngineBinder] binds it.
    ///
    /// T-0155: the engine must not accept TCP connections before the FixLibrary is connected,
    /// which closes the logon-vs-library-handshake race in which a client's first business message
    /// reached an engine-managed session and was unrecoverably dropped (no inbound archive to
    /// replay it from — see the SessionExistsHandler note). T-0092: `bindAtStartup(false)` comes
    /// after `bindTo`, which sets `bindAtStartup(true)` itself; in the other order the engine bound
    /// at launch, a cold spare's too, which took the active session's port whenever it was free.
    ///
    /// @param cfg the engine's configuration
    /// @param bindHost the acceptor's host
    /// @param port the acceptor's port
    static void bindLater(final EngineConfiguration cfg, final String bindHost, final int port) {
        cfg.bindTo(bindHost, port).bindAtStartup(false);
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
        private final boolean deferred;
        private final long timeoutMs;

        EngineBinder(final String roleTagArg, final FixEngine engineArg, final FixLibrary libraryArg) {
            this(roleTagArg, engineArg, libraryArg, false);
        }

        EngineBinder(final String roleTagArg, final FixEngine engineArg, final FixLibrary libraryArg,
                final boolean deferredArg) {
            this(roleTagArg, engineArg, libraryArg, deferredArg, CONNECT_TIMEOUT_MS);
        }

        /// A binder that waits up to `timeoutMsArg` for the library, and again for the bind.
        ///
        /// @param roleTagArg the engine's role, for the log
        /// @param engineArg the engine
        /// @param libraryArg its library
        /// @param deferredArg whether the bind waits until the process is named active
        /// @param timeoutMsArg how long to wait for the library to connect, and for the bind
        EngineBinder(final String roleTagArg, final FixEngine engineArg, final FixLibrary libraryArg,
                final boolean deferredArg, final long timeoutMsArg) {
            this.roleTag = roleTagArg;
            this.engine = engineArg;
            this.library = libraryArg;
            this.deferred = deferredArg;
            this.timeoutMs = timeoutMsArg;
        }

        /// Binds at start, unless the bind is deferred (T-0092: a cold-spare session binds when
        /// it is named active, through [#bindWhenLibraryConnected]).
        public void bindAtStart() {
            if (deferred) {
                LOG.info("Session-layer Artio[{}] acceptor port left unbound (cold spare)", roleTag);
                return;
            }
            bindWhenLibraryConnected();
        }

        /// Waits for the library-engine handshake to complete (driven by
        /// the already-running poller thread), then binds the acceptor
        /// port. Fails the context if the library never connects — an
        /// unbound engine would otherwise hang every client logon.
        public void bindWhenLibraryConnected() {
            final long deadlineNs = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (!library.isConnected()) {
                if (System.nanoTime() > deadlineNs) {
                    throw new IllegalStateException(
                            "Artio[" + roleTag + "] library did not connect within "
                                    + timeoutMs + " ms; acceptor port left unbound");
                }
                LockSupport.parkNanos(1_000_000L);
            }
            bindAcceptor(deadlineNs);
            LOG.info("Session-layer Artio[{}] acceptor port bound (library connected)", roleTag);
        }

        /// Asks the engine to bind its acceptor and waits for its answer: `FixEngine.bind()` only
        /// enqueues the request, and a refused bind (the port taken, for one) is reported in its
        /// reply. A refusal is retried until the deadline, so that a port released a moment later
        /// (a replaced process's, in `TIME_WAIT`) is taken; then the error is raised, so the
        /// process does not report an acceptor that is not there.
        private void bindAcceptor(final long deadlineNs) {
            final long bindDeadlineNs = Math.max(deadlineNs,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs));
            while (!tryBind(bindDeadlineNs)) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
            }
        }

        /// One bind request: whether the engine bound its acceptor; a refusal past the deadline is
        /// raised.
        private boolean tryBind(final long bindDeadlineNs) {
            final Reply<?> reply = engine.bind();
            if (reply == null) {
                if (System.nanoTime() > bindDeadlineNs) {
                    throw new IllegalStateException("Artio[" + roleTag + "] engine took no bind request");
                }
                return false;
            }
            while (reply.isExecuting()) {
                LockSupport.parkNanos(1_000_000L);
            }
            if (reply.hasCompleted()) {
                return true;
            }
            final String why = reply.hasErrored() ? reply.error().toString() : String.valueOf(reply.state());
            if (System.nanoTime() > bindDeadlineNs) {
                throw new IllegalStateException("Artio[" + roleTag + "] could not bind its acceptor: " + why,
                        reply.error());
            }
            LOG.warn("Session-layer Artio[{}] acceptor bind refused ({}); retrying", roleTag, why);
            return false;
        }
    }

    // -------------------------------------------------------------------
    // shared helpers
    // -------------------------------------------------------------------

    static FixEngine launchEngine(final String roleTag, final String bindHost, final int port,
                                          final String aeronDirectory,
                                          final OrderEntryAuthenticationStrategy authStrategy,
                                          final AuthenticationStrategy engineAuthentication,
                                          final int inboundStreamId, final int outboundStreamId,
                                          final ArtioTempArtifacts tempArtifacts,
                                          final AeronClientTerminationGuard guard,
                                          final @Nullable OrderEntrySessionStore sessionStore,
                                          final @Nullable SlowConsumerLimit slowConsumer,
                                          final @Nullable MessageBuffers buffers,
                                          final @Nullable OeSessionSetup setup,
                                          final IntConsumer onBound) {
        final Path logDir = tempArtifacts.newPath("artio-session-" + roleTag);
        logDir.toFile().mkdirs();
        // T-0129 slice 4c2c — per-engine monitoring file. Multiple Artio
        // engines in one JVM collide on the default `monitoring` filename
        // inside their shared logFileDir; the SBE control-plane engine
        // configures the same monitoring path explicitly (see
        // MdSbeConfiguration.controlPlaneMonitoringFile). Without this
        // override, the second-launched engine silently fails to connect
        // its library — sessionExists fires but onSessionAcquired never does.
        final String monitoringFile = tempArtifacts.newPath("artio-engine-" + roleTag + "-monitoring").toString();

        EngineConfiguration cfg = new EngineConfiguration()
                .libraryAeronChannel("aeron:ipc")
                .logFileDir(logDir.toString())
                .deleteLogFileDirOnStart(true)
                .logInboundMessages(false)
                .logOutboundMessages(false)
                .lookupDefaultAcceptorfixDictionary(true)
                .messageValidationStrategy(MessageValidationStrategy.none())
                .printStartupWarnings(false)
                // T-0181: order entry's composes the password checks with the session's dialect.
                .authenticationStrategy(engineAuthentication)
                .monitoringFile(monitoringFile)
                .inboundLibraryStream(inboundStreamId)
                .outboundLibraryStream(outboundStreamId);
        applyLimits(cfg, slowConsumer, buffers);
        bindLater(cfg, bindHost, port);
        // T-0270: the port bound (a free one, for 0) is reported for the readiness file.
        cfg.channelSupplierFactory(c -> new PortReportingChannelSupplier(c, onBound));

        if (!aeronDirectory.isBlank()) {
            cfg.aeronContext().aeronDirectoryName(aeronDirectory);
        }
        applyStores(cfg, authStrategy, sessionStore);
        applySetup(cfg, setup);

        // T-0295: an engine that waits too long for an archive recording, or to close, says so.
        cfg.archiverIdleStrategy(new ArchiverStallReporter(roleTag + "-engine",
                () -> cfg.aeronContext().aeronDirectoryName()));
        // T-0295: not while another engine's publications are still on its library streams.
        DriverCounters.awaitStreamsFree(roleTag + "-engine", cfg);
        guard.protect(cfg, roleTag + "-engine");
        FixEngine engine = FixEngine.launch(cfg);
        LOG.info("Session-layer Artio FixEngine[{}] launched: {}:{} logFileDir={}",
                roleTag, bindHost, port, logDir);
        return engine;
    }

    /// ADR 045 and T-0355: the engine's limits on a slow client, and its message buffers, where set.
    ///
    /// @param cfg the engine's configuration
    /// @param slowConsumer the limits on a client that does not read its connection, if set
    /// @param buffers the message buffers, if set
    static void applyLimits(final EngineConfiguration cfg, final @Nullable SlowConsumerLimit slowConsumer,
            final @Nullable MessageBuffers buffers) {
        if (slowConsumer != null) {
            // ADR 045: a client that does not read its connection is disconnected alone, past either
            // limit; what the engine accepted is numbered and archived, so it recovers by resend.
            cfg.senderMaxBytesInBuffer(slowConsumer.maxBufferBytes())
                    .slowConsumerTimeoutInMs(slowConsumer.timeout().toMillis());
        }
        if (buffers != null) {
            // T-0355: the largest FIX message read and sent (an RFQ list must fit); start-up has checked
            // the receiver's is at least the session's, as Artio requires.
            cfg.receiverBufferSize(buffers.receiverBytes());
            cfg.sessionBufferSize(buffers.sessionBytes());
        }
    }

    /// T-0182: the order-entry engine's session keys, its FIXT.1.1 dictionary beside the default, if
    /// it accepts FIXT.1.1, and what it writes on its Logons. Drop copy has none of it.
    ///
    /// @param cfg the engine's configuration
    /// @param setup the order-entry sessions' setup; `null` for drop copy
    static void applySetup(final EngineConfiguration cfg, final @Nullable OeSessionSetup setup) {
        if (setup != null) {
            applySessions(cfg, setup);
            if (setup.acceptsFixt()) {
                cfg.overrideAcceptorFixDictionary(FixDictionaryImpl.class);
            }
        }
    }

    /// T-0182: what the order-entry engine and its library must both have: the sessions' keys, and
    /// `DefaultApplVerID (1137)` on the FIXT.1.1 Logons they write. (A session the library has writes its
    /// own, the reply to a `ResetSeqNumFlag=Y` Logon among them.)
    ///
    /// @param cfg the engine's or the library's configuration
    /// @param setup the order-entry sessions' setup
    static void applySessions(final CommonConfiguration cfg, final OeSessionSetup setup) {
        cfg.sessionIdStrategy(setup.newKeyStrategy());
        cfg.sessionCustomisationStrategy(new MdFixtLogonCustomisationStrategy(OeSessionSetup.FIXT_APPL_VER_ID));
    }

    /// T-0237: where the engine keeps its sessions.
    ///
    /// @param cfg the engine's configuration
    /// @param authStrategy the Logon authentication (it says which Logons start afresh)
    /// @param sessionStore the order-entry session store, if any
    static void applyStores(final EngineConfiguration cfg, final OrderEntryAuthenticationStrategy authStrategy,
            final @Nullable OrderEntrySessionStore sessionStore) {
        if (sessionStore != null) {
            // T-0237 (the exchange model): the sessions' messages are logged, and their numbers
            // kept across logons within a trading day, so a client's resend request is answered with the messages
            // themselves, the reports made while it was logged off among them (OfflineSessions). Artio keeps
            // numbers only with both logs on. A Logon that resets, or starts again at 1 (unless it is the first
            // since the venue's end-of-day reset), starts afresh (OrderEntryAuthenticationStrategy#startsAfresh).
            final SessionPersistenceStrategy persistence = logon -> authStrategy.startsAfresh(logon)
                    ? PersistenceLevel.TRANSIENT_SEQUENCE_NUMBERS : PersistenceLevel.PERSISTENT_SEQUENCE_NUMBERS;
            cfg.logInboundMessages(true)
                    .logOutboundMessages(true)
                    .sessionPersistenceStrategy(persistence);
            sessionStore.configure(cfg);
        }
    }

    static FixLibrary connectLibrary(final String roleTag, final FixEngine engine,
                                              final SessionAcquireHandler acquireHandler,
                                              final ArtioTempArtifacts tempArtifacts,
                                              final int inboundStreamId, final int outboundStreamId,
                                              final AeronClientTerminationGuard guard,
                                              final @Nullable LibrarySessionRequests requests,
                                              final @Nullable Consumer<Boolean> connected,
                                              final @Nullable LongConsumer handedBack,
                                              final @Nullable Consumer<Session> acquiring,
                                              final @Nullable OeSessionSetup setup) {
        final FixLibrary[] libRef = new FixLibrary[1];
        // T-0325: only an engine that logs its inbound messages can replay them (drop copy does not).
        final boolean replayFromLogon = engine.configuration().logInboundMessages();
        SessionExistsHandler existsHandler = (lib, sessionId, localCompId, localSubId, localLocId,
                                              remoteCompId, remoteSubId, remoteLocId,
                                              logonReceivedSequenceNumber, logonSequenceIndex) -> {
            // Displacement detection (T-0129 4c1) lives in
            // ArtioMarketAcceptor.registerSession (T-0155), which fires on
            // acquire and sees the same composite-key collision.
            LOG.info("Session-layer Artio[{}] session exists at engine: id={} {}->{}",
                    roleTag, sessionId, localCompId, remoteCompId);
            if (requests != null && libRef[0] != null) {
                requests.request(libRef[0], sessionId, replayFromLogon, logonReceivedSequenceNumber,
                        logonSequenceIndex);
            } else {
                requestSession(libRef[0], sessionId, replayFromLogon, logonReceivedSequenceNumber,
                        logonSequenceIndex);
            }
        };
        // T-0456: the order-entry library's requests count each hand-over of a session.
        // T-0469: then, once the session is registered, what waited for it is sent.
        // T-0181: and marks the session the order-entry library's, for its dialect binding.
        SessionAcquireHandler acquire = requests == null ? acquireHandler : (session, info) -> {
            requests.acquired(session);
            if (acquiring != null) {
                acquiring.accept(session);
            }
            SessionHandler handler = acquireHandler.onSessionAcquired(session, info);
            if (handedBack != null) {
                handedBack.accept(session.id());
            }
            return handler;
        };
        LibraryConfiguration cfg = new LibraryConfiguration()
                .sessionAcquireHandler(acquire)
                .sessionExistsHandler(existsHandler)
                .libraryAeronChannels(List.of("aeron:ipc"));
        // T-0355: the library encodes what its sessions send into a buffer of its own; it is the engine's
        // size, so a message the engine may send fits.
        cfg.sessionBufferSize(engine.configuration().sessionBufferSize());
        // T-0262: Artio puts a library's monitoring file in `fix-library-<id>` under the temporary
        // folder by default and never removes it on close (4 MB each).
        cfg.monitoringFile(tempArtifacts.newMonitoringFile("artio-library-" + roleTag));
        if (setup != null) {
            applySessions(cfg, setup);
        }
        cfg.inboundLibraryStream(inboundStreamId);
        cfg.outboundLibraryStream(outboundStreamId);
        cfg
                .libraryConnectHandler(new LibraryConnectHandler() {
                    @Override
                    public void onConnect(final FixLibrary library) {
                        LOG.info("Session-layer Artio[{}] FixLibrary connected: libraryId={}",
                                roleTag, library.libraryId());
                        if (connected != null) {
                            connected.accept(Boolean.TRUE);
                        }
                    }

                    @Override
                    public void onDisconnect(final FixLibrary library) {
                        LOG.info("Session-layer Artio[{}] FixLibrary disconnected: libraryId={}",
                                roleTag, library.libraryId());
                        // T-0456: the order-entry acceptor's hold after a stall waits for the reconnect.
                        if (connected != null) {
                            connected.accept(Boolean.FALSE);
                        }
                    }
                });
        cfg.aeronContext().aeronDirectoryName(engine.configuration().aeronContext().aeronDirectoryName());

        guard.protect(cfg, roleTag + "-library");
        FixLibrary library = FixLibrary.connect(cfg);
        libRef[0] = library;
        LOG.info("Session-layer Artio[{}] FixLibrary launched: libraryId={}", roleTag, library.libraryId());
        return library;
    }

    /// The library asks for a session the engine says exists, once the library is connected.
    ///
    /// T-0325: the engine hands the session over just after its Logon reply, and a client may write
    /// at once. The engine logs every inbound message (T-0237), so the library asks for what arrived
    /// since the Logon to be replayed to it as it takes the session: nothing sent in that window is
    /// lost. (Before, NO_MESSAGE_REPLAY dropped it without a reject; T-0155 had no inbound log to
    /// replay from.) The order-entry library asks through [LibrarySessionRequests] (T-0456), which
    /// replays a session handed back after a reconnect from the last message taken, not the Logon,
    /// and acts on the engine's answer; this is the drop-copy library's request.
    ///
    /// @param current the library, `null` before it is connected
    /// @param sessionId the session's id
    /// @param replayFromLogon whether the engine logs inbound messages, so can replay them
    /// @param logonReceivedSequenceNumber the Logon's sequence number
    /// @param logonSequenceIndex the Logon's sequence index
    static void requestSession(final @Nullable FixLibrary current, final long sessionId,
            final boolean replayFromLogon, final int logonReceivedSequenceNumber, final int logonSequenceIndex) {
        if (current == null) {
            return;
        }
        if (replayFromLogon) {
            current.requestSession(sessionId, logonReceivedSequenceNumber, logonSequenceIndex, 5_000L);
        } else {
            current.requestSession(sessionId, FixLibrary.NO_MESSAGE_REPLAY, FixLibrary.NO_MESSAGE_REPLAY, 5_000L);
        }
    }

    /// ADR 045: the order-entry engine's limits on a client that does not read its connection.
    ///
    /// @param maxBufferBytes the bytes it may leave unread
    /// @param timeout how long it may stay slow
    record SlowConsumerLimit(int maxBufferBytes, Duration timeout) { }

    /// T-0355: the order-entry engine's message buffers: the largest FIX message it reads, and the
    /// largest a session sends.
    ///
    /// @param receiverBytes `market.artio.engine.receiver-buffer-size`
    /// @param sessionBytes `market.artio.engine.session-buffer-size`
    record MessageBuffers(int receiverBytes, int sessionBytes) { }
}
