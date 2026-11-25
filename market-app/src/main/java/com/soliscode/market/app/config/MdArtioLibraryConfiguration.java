/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;
import com.soliscode.market.marketdata.MdEventPump;
import com.soliscode.market.marketdata.fixmd.MarketDataArtioAcceptor;
import com.soliscode.market.marketdata.fixmd.MdArtioFixWriterPool;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;
import com.soliscode.market.session.InstrumentDiscovery;
import com.soliscode.market.session.SessionOutboundWriter;

import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.LibraryConnectHandler;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionExistsHandler;

/// T-0121 — `FixLibrary` infrastructure for the market-data role.
///
/// Only active when `market.artio.market-data.enabled=true`. Provides:
///   - a `FixLibrary` bean connected to the venue's Artio engine via the
///     `aeron:ipc` channel,
///   - a no-op `SessionAcquireHandler` skeleton that accepts inbound
///     sessions (logs the acquisition; doesn't process application
///     messages yet — `35=V MarketDataRequest` handling lands in a later
///     T-0121 commit),
///   - a managed background thread that drives `library.poll(...)` so
///     Artio can process inbound traffic.
///
/// **Migration shape.** T-0121 Wave 4 retired the legacy QFJ
/// `MarketDataFIXAcceptor`. This configuration is now the only MD
/// acceptor path; it activates whenever the F-038 plugin subsystem
/// (`market.md-fix.enabled=true`) is on. The Artio engine binds to
/// `market.market-data.port` (sourced via `MarketDataProperties`, not
/// `market.artio.market-data.port`) so existing test configurations
/// don't have to duplicate the port number.
@Configuration
@Import(AeronClientGuardConfiguration.class)
@ConditionalOnProperty(name = "market.md-fix.enabled", havingValue = "true", matchIfMissing = true)
public class MdArtioLibraryConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(MdArtioLibraryConfiguration.class);

    /// Creates the configuration class. Bean methods do the actual wiring.
    public MdArtioLibraryConfiguration() { }

    /// Production [MdRequestReceiver] — [MdArtioRequestAdapter] wires
    /// the decoded `35=V` into [MdFixAcceptorBridge#onSubscribeArtio]
    /// (and the unsubscribe / disconnect equivalents). Active only when
    /// the bridge bean is present (i.e. `market.md-fix.enabled=true`);
    /// without the bridge, falls back to [LoggingMdRequestReceiver]
    /// (the integration-test path that does not boot the bridge).
    ///
    /// @param bridge          the F-038 acceptor bridge
    /// @param depthCacheStore symbol → instrumentId source
    /// @param marketData      market-data properties tree
    /// @param maxSubscriptions the venue's limit on subscriptions across all sessions
    ///                        (`market.market-data.max-subscriptions`); 0 for none (T-0259)
    /// @return the adapter
    @Bean
    @ConditionalOnMissingBean(MdRequestReceiver.class)
    public MdRequestReceiver mdArtioRequestReceiver(
            final MdFixAcceptorBridge bridge,
            final DepthCacheStore depthCacheStore,
            final MarketDataProperties marketData,
            @Value("${market.market-data.max-subscriptions:0}") final int maxSubscriptions) {
        final MarketDataProperties.Incremental inc = marketData.incremental();
        final boolean incrementalEnabled = inc != null && inc.enabled();
        final Integer maxSubsPerSession = marketData.maxSubscriptionsPerSession();
        final Integer maxSymsPerReq = marketData.maxSymbolsPerRequest();
        if (maxSubscriptions < 0) {
            throw new IllegalStateException("market.market-data.max-subscriptions: " + maxSubscriptions
                    + " is negative");
        }
        final MdArtioRequestAdapter adapter = new MdArtioRequestAdapter(
                bridge, depthCacheStore,
                incrementalEnabled, maxSubsPerSession, maxSymsPerReq);
        // T-0259: the venue-wide limit on subscriptions.
        adapter.setMaxSubscriptions(maxSubscriptions);
        return adapter;
    }

    /// Per-session-affinity writer pool. Each writer drains its own
    /// SPSC frame queue, frames the wire bytes via [com.soliscode.market.marketdata.fixmd.MdArtioFixFramer],
    /// and sends via `Session.trySend(DirectBuffer)`. Pool sizing
    /// matches the QFJ `MdFixWriterPool`
    /// defaults (writer count = 1, queue + slot capacity = 1024,
    /// per-slot frame buffer = 8 KB) — Step 8 may revise after
    /// `MarketDataLatencyIT` reports.
    ///
    /// The `bridge` parameter is an [ObjectProvider] because the wiring
    /// graph is cyclic — dispatcher → writer-pool → bridge → dispatcher —
    /// and `MdFixAcceptorBridge` is `final`, so Spring's CGLIB-based
    /// `@Lazy` proxy can't subclass it. The writer-pool only reaches
    /// into the bridge at send-time (via the captured resolver lambda),
    /// not construction-time, so `ObjectProvider.getObject()` defers the
    /// actual lookup until the cycle is broken.
    ///
    /// @param bridgeProvider  the F-038 acceptor bridge provider
    /// @param metrics         the metrics holder
    /// @return the writer pool (not yet started — the acceptor starts it)
    @Bean
    public MdArtioFixWriterPool mdArtioFixWriterPool(
            final ObjectProvider<MdFixAcceptorBridge> bridgeProvider,
            final MdFixMetrics metrics) {
        return MdArtioFixWriterPool.create(
                /*writerCount=*/ 1,
                /*queueCapacity=*/ 1024,
                /*poolCapacity=*/ 1024,
                sub -> bridgeProvider.getObject().artioSessionResolver().resolve(sub),
                metrics,
                /*bodyBufferCapacity=*/ 8192,
                // T-0259: sends under the market-data library's publication lock.
                LockedArtioFrameSender.INSTANCE);
    }

    /// Production [MarketDataArtioAcceptor] — owns the writer-pool
    /// lifecycle and the synthetic-initial-snapshot drain.
    /// Replaces the QFJ `MarketDataFIXAcceptor`
    /// on the Artio path; the QFJ acceptor bean is suppressed when
    /// `market.artio.market-data.enabled=true`.
    ///
    /// T-0143 / ADR-033: in primary shapes (an [MdEventPump] bean is
    /// present) the pump owns the snapshot drain on the same thread that
    /// drives the broker fan-out, restoring the `MdFixEventDispatcher`
    /// single-driver invariant; the acceptor skips its own
    /// `md-snapshot-delivery` thread and the bridge's pending-snapshot
    /// wakeup unparks the pump. In relay/standby shapes (no pump) the
    /// acceptor spawns its legacy drain thread as before.
    ///
    /// @param writerPool   the Artio writer pool
    /// @param bridge       the F-038 acceptor bridge
    /// @param leaseHolder  market-data lease holder
    /// @param mdEventPump  the MD event pump (primary shapes only)
    /// @return the acceptor
    @Bean(initMethod = "start", destroyMethod = "stop")
    public MarketDataArtioAcceptor marketDataArtioAcceptor(
            final MdArtioFixWriterPool writerPool,
            final MdFixAcceptorBridge bridge,
            final MarketDataLeaseHolder leaseHolder,
            final @Autowired(required = false) MdEventPump mdEventPump) {
        MarketDataArtioAcceptor acceptor =
                new MarketDataArtioAcceptor(writerPool, bridge, leaseHolder);
        if (mdEventPump != null) {
            acceptor.setExternalSnapshotDrain(mdEventPump::wake);
            mdEventPump.setAuxiliary(() -> {
                if (leaseHolder.isHeld()) {
                    bridge.drainPendingInitialSnapshots();
                    // T-0169: stream any queued REPLAY-recovery ranges.
                    bridge.drainPendingReplayRequests();
                    // T-0140: converge any full-refresh subscriber lagging the
                    // committed book (self-heals a dropped post-rest fan-out).
                    bridge.convergeSnapshots();
                }
            });
        }
        return acceptor;
    }

    /// `SessionAcquireHandler` that hands every acquired session a fresh
    /// [MdArtioSessionHandler]. The handler decodes `35=V` via Artio's
    /// [uk.co.real_logic.artio.otf.OtfParser] and dispatches the
    /// subscribe / unsubscribe through the injected [MdRequestReceiver].
    ///
    /// @param receiver dispatch target for decoded `35=V`
    /// @param applVerIdValidatorProvider T-0034 per-message `ApplVerID (1128)`
    ///        validator (DIC-4), present only when the F-038 plugin subsystem is
    ///        enabled; each acquired session's handler runs it before dispatch
    /// @param mdArtioSessions records each acquired session (T-0208)
    /// @param slotControl T-0266: in a market-data process of a scaled-out layer, resumes a session
    ///        recorded by another process before its Logon is answered
    /// @param sessionStates T-0266: where, in such a process, a session's requests are recorded
    /// @param instrumentServiceProvider Feature 041 RD-4: the venue's instruments, by which a request
    ///        may name an instrument by `SecurityID`
    /// @param discoveryProvider Feature 041 RD-6: the venue's instrument discovery; when the process
    ///        has none (no order-entry layer) one is made over the instruments
    /// @param featuresProvider Feature 041 RD-7: the feature catalog gating 35=x and 35=c
    /// @return the session-acquire handler
    @Bean
    public SessionAcquireHandler mdArtioSessionAcquireHandler(
            final MdRequestReceiver receiver,
            final ObjectProvider<MdApplVerIdValidator> applVerIdValidatorProvider,
            final MdArtioSessions mdArtioSessions,
            final ObjectProvider<MarketDataSlotControl> slotControl,
            final ObjectProvider<MdSessionStates> sessionStates,
            final ObjectProvider<InstrumentService> instrumentServiceProvider,
            final ObjectProvider<InstrumentDiscovery> discoveryProvider,
            final ObjectProvider<MarketFeatureSet> featuresProvider) {
        final MdApplVerIdValidator applVerIdValidator = applVerIdValidatorProvider.getIfAvailable();
        final InstrumentService instrumentService = instrumentServiceProvider.getIfAvailable();
        InstrumentDiscovery discovery = discoveryProvider.getIfAvailable();
        if (discovery == null && instrumentService != null) {
            discovery = new InstrumentDiscovery(instrumentService);
        }
        final InstrumentDiscovery mdDiscovery = discovery;
        final MarketFeatureSet features = featuresProvider.getIfAvailable();
        return (session, acquiredInfo) -> {
            LOG.info("MD Artio session acquired: id={} compId={}/{}",
                    session.id(), session.compositeKey().localCompId(), session.compositeKey().remoteCompId());
            mdArtioSessions.onAcquired(session);
            MarketDataSlotControl control = slotControl.getIfAvailable();
            List<byte[]> replay = control != null ? control.resume(session) : List.of();
            return new MdArtioSessionHandler(receiver, applVerIdValidator, sessionStates.getIfAvailable(), replay,
                    instrumentService,
                    mdDiscovery != null ? new MdInstrumentDiscoveryResponder(mdDiscovery, features) : null);
        };
    }

    /// T-0208: the MD sessions this library has acquired (see [MdArtioSessions]).
    ///
    /// @return the registry
    @Bean
    public MdArtioSessions mdArtioSessions() {
        return new MdArtioSessions();
    }

    /// `FixLibrary` connected to the venue's `FixEngine` over `aeron:ipc`.
    /// Library poll happens on the [LibraryPoller] background thread; the
    /// library itself is lifecycle-managed (close on Spring destroy).
    ///
    /// **Inbound session acquisition pattern.** Artio's engine fires
    /// `sessionExistsHandler.onSessionExists` on every connected library
    /// when an inbound Logon completes. The library must then explicitly
    /// call `library.requestSession(sessionId, ...)` to take ownership —
    /// `sessionAcquireHandler.onSessionAcquired` fires once the request
    /// completes. The session-exists handler here issues that request
    /// directly so all inbound MD sessions land at this library.
    ///
    /// @param engine               the venue's Artio engine
    /// @param acquireHandler       session-acquire handler bean
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @param tempArtifacts where the library's monitoring file goes, removed on close (T-0262)
    /// @param fixtLogonCustomisation T-0455: stamps `DefaultApplVerID` on the FIXT.1.1 Logons this
    ///        library writes, present when a FIXT.1.1 dialect plugin is loaded
    /// @return the connected library
    @Bean(destroyMethod = "")
    public FixLibrary mdArtioFixLibrary(
            @Qualifier("artioFixEngine") final FixEngine engine,
            @Qualifier("mdArtioSessionAcquireHandler")
                    final SessionAcquireHandler acquireHandler,
            final AeronClientTerminationGuard guard,
            final ArtioTempArtifacts tempArtifacts,
            final ObjectProvider<MdFixtLogonCustomisationStrategy> fixtLogonCustomisation) {
        final FixLibrary[] libRef = new FixLibrary[1];
        SessionExistsHandler existsHandler = (lib, sessionId, localCompId, localSubId, localLocId,
                                              remoteCompId, remoteSubId, remoteLocId,
                                              usernamePassword, logonReceivedSequenceNumber) -> {
            LOG.info("MD Artio session exists at engine: id={} localCompId={} remoteCompId={}",
                    sessionId, localCompId, remoteCompId);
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
                // T-0262: not Artio's default `fix-library-<id>`, which is never removed.
                .monitoringFile(tempArtifacts.newMonitoringFile("artio-library-md"))
                .libraryAeronChannels(List.of("aeron:ipc"))
                .sessionAcquireHandler(acquireHandler)
                .sessionExistsHandler(existsHandler)
                .libraryConnectHandler(new LibraryConnectHandler() {
                    @Override
                    public void onConnect(final FixLibrary library) {
                        LOG.info("MD Artio FixLibrary connected: libraryId={}", library.libraryId());
                    }

                    @Override
                    public void onDisconnect(final FixLibrary library) {
                        LOG.info("MD Artio FixLibrary disconnected: libraryId={}", library.libraryId());
                    }
                });
        cfg.aeronContext().aeronDirectoryName(engine.configuration().aeronContext().aeronDirectoryName());
        // T-0199: talk to this engine on its own library streams, never the Artio defaults.
        cfg.inboundLibraryStream(engine.configuration().inboundLibraryStream());
        cfg.outboundLibraryStream(engine.configuration().outboundLibraryStream());
        applyLogonCustomisation(cfg, fixtLogonCustomisation.getIfAvailable());

        guard.protect(cfg, "md-library");
        FixLibrary library = FixLibrary.connect(cfg);
        libRef[0] = library;
        LOG.info("MD Artio FixLibrary launched: libraryId={}", library.libraryId());
        return library;
    }

    /// T-0455: the library's FIXT.1.1 Logon customisation, the engine's own. A session acquired by
    /// the library writes its Logons itself (the reply to a `ResetSeqNumFlag=Y` Logon among them),
    /// with the library's strategy, not the engine's; without `DefaultApplVerID (1137)` the FIXT
    /// `LogonEncoder` refuses the reply and the connection is dropped.
    ///
    /// @param cfg the library's configuration
    /// @param fixtCustomisation stamps `DefaultApplVerID` on FIXT.1.1 Logons, present when a FIXT.1.1
    ///        dialect plugin is loaded; without it the library keeps Artio's default
    static void applyLogonCustomisation(final LibraryConfiguration cfg,
            final @Nullable MdFixtLogonCustomisationStrategy fixtCustomisation) {
        if (fixtCustomisation != null) {
            cfg.sessionCustomisationStrategy(fixtCustomisation);
            LOG.info("MD Artio FixLibrary: FIXT.1.1 Logon DefaultApplVerID customisation registered");
        }
    }

    /// Background thread that drives `library.poll(...)` so Artio can
    /// process inbound traffic. Without this poll the library will time
    /// out from the engine's perspective.
    ///
    /// @param library    library to poll
    /// @param properties config for the idle-park duration
    /// @param bridge     the market-data bridge, whose slow-consumer disconnects (T-0216) are
    ///                   carried out on this thread, the one that owns the sessions
    /// @param mdArtioSessions the acquired sessions, whose requested disconnects (T-0228) are
    ///                   carried out on this thread too
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @return the running poller
    @Bean(initMethod = "start", destroyMethod = "stop")
    public LibraryPoller mdArtioLibraryPoller(
            @Qualifier("mdArtioFixLibrary") final FixLibrary library,
            final ArtioProperties properties,
            final ObjectProvider<MdFixAcceptorBridge> bridge,
            final MdArtioSessions mdArtioSessions,
            final AeronClientTerminationGuard guard) {
        return new LibraryPoller(library, properties.marketData().libraryPollIdleMs(), () -> {
            final MdFixAcceptorBridge b = bridge.getIfAvailable();
            // T-0255: the slow-consumer disconnects write to the library other threads send to.
            return mdArtioSessions.drainDisconnects() + (b != null && b.slowConsumerDisconnectsPending()
                    ? SessionOutboundWriter.locked(library,
                            () -> b.drainSlowConsumerDisconnects(SessionOutboundWriter::requestDisconnect)) : 0);
        }).guardedBy(guard, "md-library");
    }

    /// Background-thread driver for `library.poll(int)`. Polls until the
    /// library closes; managed lifecycle via Spring's
    /// `initMethod="start"` / `destroyMethod="stop"`.
    public static final class LibraryPoller {

        private static final int POLL_FRAGMENT_LIMIT = 10;

        private final FixLibrary library;
        private final long idleParkNanos;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private final IntSupplier afterPoll;
        private volatile @Nullable Thread thread;
        private volatile @Nullable AeronClientTerminationGuard guard;
        private volatile String clientName = "library";

        LibraryPoller(final FixLibrary libraryArg, final int idleMs) {
            this(libraryArg, idleMs, () -> 0);
        }

        LibraryPoller(final FixLibrary libraryArg, final int idleMs, final IntSupplier afterPollArg) {
            this.library = libraryArg;
            this.idleParkNanos = idleMs * 1_000_000L;
            this.afterPoll = afterPollArg;
        }

        /// T-0225: has the poller report a fatal Aeron error to the guard and stop, where it
        /// would otherwise die with an uncaught exception and leave the library unpolled.
        ///
        /// @param guardArg      the process's Aeron termination guard
        /// @param clientNameArg the library's name for the log
        /// @return this poller
        LibraryPoller guardedBy(final AeronClientTerminationGuard guardArg, final String clientNameArg) {
            this.guard = guardArg;
            this.clientName = clientNameArg;
            return this;
        }

        /// Starts the poll thread. Called by Spring on bean init.
        public void start() {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            thread = new Thread(this::pollLoop, "md-artio-library-poller");
            thread.setDaemon(true);
            thread.start();
            LOG.info("MD Artio library poller started: idleParkNanos={}", idleParkNanos);
        }

        /// Signals the poll thread to stop and waits briefly for it to
        /// exit. Called by Spring on bean destroy.
        public void stop() {
            running.set(false);
            Thread t = thread;
            if (t != null) {
                t.interrupt();
                try {
                    t.join(2_000L);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            LOG.info("MD Artio library poller stopped");
        }

        private void pollLoop() {
            while (running.get() && !library.isClosed()) {
                if (!pollOnce()) {
                    return;
                }
            }
        }

        /// One turn of the poll loop: polls the library, runs the after-poll work, and parks when
        /// there was none (`idleParkNanos == 0` busy-spins, for perf tuning).
        ///
        /// @return `false` when the guard has taken a fatal Aeron error and the poller stops
        boolean pollOnce() {
            int work;
            try {
                work = SessionOutboundWriter.poll(library, POLL_FRAGMENT_LIMIT);
            } catch (final RuntimeException e) {
                // T-0225: a library's Aeron client rethrows its errors to the poller.
                final AeronClientTerminationGuard g = guard;
                if (g != null && g.onPollFailure(clientName, e)) {
                    return false;
                }
                throw e;
            }
            work += afterPoll.getAsInt();
            if (work == 0 && idleParkNanos > 0L) {
                LockSupport.parkNanos(idleParkNanos);
            }
            return true;
        }
    }
}
