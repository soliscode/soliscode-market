/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;


import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.fixt.FixDictionaryImpl;
import uk.co.real_logic.artio.messages.InitialAcceptedSessionOwner;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;

/// T-0120 — shared Aeron Media Driver + Artio FIX Engine infrastructure.
///
/// All beans are created only when `market.artio.enabled=true`; the default
/// (`false`) leaves the subsystem dormant so the venue's existing QFJ
/// boot path is unchanged. T-0121 (MD migration) and T-0123 (session
/// migration) flip the default to `true` and add the per-role FIX session
/// configurations.
///
/// **Lifecycle.** Spring boot starts the `MediaDriver` first, then the
/// `FixEngine`; shutdown is reverse order. Both expose `close()` for clean
/// teardown.
///
/// **What this config does NOT do.** No FIX session bindings, no per-role
/// acceptor wiring, no message handlers. T-0120's goal is to verify the
/// toolchain boots end-to-end via the `ArtioInfrastructureSmokeTest`; production
/// FIX functionality lands in later tasks.
@Configuration
@Import({AeronClientGuardConfiguration.class, BoundPortsConfiguration.class})
@EnableConfigurationProperties(ArtioProperties.class)
@ConditionalOnProperty(name = "market.artio.enabled", havingValue = "true")
public class ArtioInfrastructureConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioInfrastructureConfiguration.class);

    /// Creates the configuration class. Bean methods do the actual wiring.
    public ArtioInfrastructureConfiguration() { }

    /// Embedded Aeron `MediaDriver`. Started before any Artio engine; stopped
    /// after every Artio engine in the context. Spring's destroy ordering
    /// honours bean dependencies — `FixEngine` declares the driver as a
    /// constructor arg, so the driver outlives the engine on shutdown.
    ///
    /// When `market.artio.external-driver=true` the venue is using an
    /// out-of-process driver (typical prod deployment); this bean is **not**
    /// created and Aeron connects to the externally-launched driver instance
    /// via `market.artio.aeron-directory`.
    ///
    /// @param properties the Artio configuration tree
    /// @param tempArtifacts where the Aeron directory goes, removed on close (T-0262)
    /// @return the running media driver
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.artio.external-driver", havingValue = "false", matchIfMissing = true)
    public MediaDriver aeronMediaDriver(final ArtioProperties properties, final ArtioTempArtifacts tempArtifacts) {
        // T-0157: harden Aeron client-liveness. Aeron's 10 s default makes the
        // client conductor declare the driver dead on any longer CPU stall
        // (DriverTimeoutException: FATAL), killing all in-process IPC and
        // wedging the venue (orders accepted, no ExecutionReport). 60 s default
        // (configurable) tolerates realistic GC / oversubscription stalls;
        // publicationUnblockTimeoutNs MUST exceed clientLivenessTimeoutNs
        // (Aeron Configuration.validateUnblockTimeout), so set it to 2x. Mirrors
        // the proven-stable hardening T-0053 applied to the topology-C shared
        // driver.
        final long livenessNs = TimeUnit.SECONDS.toNanos(properties.clientLivenessTimeoutSeconds());
        MediaDriver.Context ctx = new MediaDriver.Context()
                .threadingMode(parseThreadingMode(properties.mediaDriverThreadingMode()))
                .clientLivenessTimeoutNs(livenessNs)
                .publicationUnblockTimeoutNs(livenessNs * 2)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true);
        if (!properties.aeronDirectory().isBlank()) {
            ctx.aeronDirectoryName(properties.aeronDirectory());
        } else {
            // Per-context unique directory: two Spring contexts in the same
            // JVM (e.g. successive @SpringBootTest classes) collide on the
            // default user-scoped Aeron dir. Suffixing with a UUID keeps each
            // context isolated.
            // T-0262: under the venue's working directory, removed on close (the driver also
            // removes it on shutdown).
            ctx.aeronDirectoryName(tempArtifacts.newPath("aeron-market").toString());
        }
        MediaDriver driver = MediaDriver.launch(ctx);
        LOG.info("Aeron MediaDriver launched: aeronDirectory={} threadingMode={}",
                driver.aeronDirectoryName(), ctx.threadingMode());
        return driver;
    }

    /// Empty Artio `FixEngine` — no FIX session bindings, no acceptor port
    /// (T-0121 / T-0123 add those). Verifies the engine wires up against the
    /// Media Driver and shuts down cleanly. The `logFileDir` defaults to a
    /// unique subdirectory under `java.io.tmpdir`; production deployments
    /// will override via configuration in T-0121 onward.
    ///
    /// The `mediaDriver` parameter is declared so Spring's dependency-driven
    /// bean ordering brings up the driver before the engine and shuts down
    /// the engine before the driver. When `external-driver=true` the
    /// `MediaDriver` bean is absent — Spring resolves the parameter to `null`
    /// via the `required = false` semantics of optional dependencies; Artio
    /// connects to the external driver through its own Aeron context.
    ///
    /// T-0155: registry of engine temp artifacts (UUID logFileDirs +
    /// monitoring files), deleted on context close. Created before the
    /// engine beans (they inject it), so Spring destroys it after the
    /// engines have closed and unmapped their files.
    ///
    /// T-0262: they go under `market.work-dir` when it is set.
    ///
    /// @param workDir the venue's working directory, or blank for `java.io.tmpdir`
    /// @return the artifact registry
    @Bean(destroyMethod = "deleteAll")
    public ArtioTempArtifacts artioTempArtifacts(@Value("${market.work-dir:}") final String workDir) {
        return ArtioTempArtifacts.in(workDir);
    }

    /// Empty Artio `FixEngine` bean wired against the Media Driver and the
    /// temp-artifact registry; the actual per-role FIX session bindings are
    /// added in later tasks.
    ///
    /// @param properties the Artio configuration tree
    /// @param marketDataProperties the market-data configuration tree
    /// @param mediaDriver embedded driver bean, or `null` when external
    /// @param tempArtifacts registry for on-close cleanup of engine temp files (T-0155)
    /// @param mdLogonAuthStrategy T-0034: MD FIXT.1.1 / application-version
    ///        Logon negotiation strategy, present only when the F-038 plugin
    ///        subsystem is enabled; registered on the MD acceptor when available
    /// @param mdFixtLogonCustomisation T-0034: stamps `DefaultApplVerID` on the
    ///        acceptor's FIXT.1.1 Logon reply, present only when a FIXT.1.1
    ///        dialect plugin is loaded
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @param soleLibrary `market.artio.market-data.sole-library` (default `true`): the engine hands
    ///        each accepted session to the market-data library at logon (T-0257)
    /// @param slotProcess T-0266: `market.market-data.slots.process`, set in a market-data process of
    ///        a scaled-out layer, whose acceptor is bound only while it holds a slot
    ///        ([MarketDataSlotControl]); blank otherwise
    /// @param boundPorts where the acceptor's port is reported once bound (T-0270)
    /// @return the running FixEngine
    @Bean(destroyMethod = "")
    public FixEngine artioFixEngine(
            final ArtioProperties properties,
            final MarketDataProperties marketDataProperties,
            final ObjectProvider<MediaDriver> mediaDriver,
            final ArtioTempArtifacts tempArtifacts,
            final ObjectProvider<MdLogonAuthenticationStrategy> mdLogonAuthStrategy,
            final ObjectProvider<MdFixtLogonCustomisationStrategy> mdFixtLogonCustomisation,
            final AeronClientTerminationGuard guard,
            final @Value("${market.artio.market-data.sole-library:true}") boolean soleLibrary,
            final @Value("${market.market-data.slots.process:}") String slotProcess,
            final BoundPorts boundPorts) {
        // Force the driver bean to materialise (when present) before we
        // launch the engine, so the Aeron IPC directory is ready.
        final MediaDriver driver = mediaDriver.getIfAvailable();

        final Path logDir = tempArtifacts.newPath("artio-engine");
        logDir.toFile().mkdirs();

        // T-0131: Artio engines collide on the default `monitoring`
        // filename when multiple engines run in one JVM (e.g. TopologyC
        // primary + relay, where the primary's session-layer engine and
        // the relay's MD engine both boot in the same fork) or when
        // multiple test forks run in parallel and the default path is
        // shared. `SessionArtioLibraryConfiguration` already sets a
        // unique monitoring file for the session-layer engines; mirror
        // that here so the MD engine doesn't fail with
        // `Failed to instantiate FixEngine: /T/fix-engine/monitoring`
        // under fork parallelism.
        final String monitoringFile = tempArtifacts.newPath("artio-engine-md-monitoring").toString();

        EngineConfiguration cfg = new EngineConfiguration()
                .libraryAeronChannel("aeron:ipc")
                .logFileDir(logDir.toString())
                .deleteLogFileDirOnStart(true)
                .monitoringFile(monitoringFile)
                // T-0120 ships the in-memory persistence mode per Q2 in
                // ADR 032 — Aeron Archive is deferred to T-0123 along with
                // warm-standby work. Disabling inbound/outbound message
                // logging keeps Artio from initialising its Archive client,
                // which otherwise fails fast on missing Archive context.
                .logInboundMessages(false)
                .logOutboundMessages(false)
                // T-0121: Artio requires a default FIX dictionary on the
                // classpath when no per-session dictionary is supplied;
                // `artio-session-codecs` ships `FixDictionaryImpl` for FIX
                // 4.4. Asking the engine to look it up at boot avoids the
                // `No FIX Dictionary specified` failure during context
                // refresh.
                .lookupDefaultAcceptorfixDictionary(true)
                // T-0034 / ADR-034: also register the FIXT.1.1 session dictionary
                // so the engine accepts a `BeginString=FIXT.1.1` Logon alongside
                // the default FIX.4.4 one. `overrideAcceptorFixDictionary` keys the
                // dictionary by its BeginString, so this is additive — FIX.4.4
                // sessions are unaffected; FIXT.1.1 sessions decode against the FIXT
                // session codecs (Logon carries DefaultApplVerID 1137).
                .overrideAcceptorFixDictionary(FixDictionaryImpl.class)
                // T-0126 tuning tip 3: skip per-message validation. The
                // MD path doesn't need session-level header validation
                // (we run with our own ingress guards); switching to
                // MessageValidationStrategy.none() removes a per-message
                // CompID-lookup + reject-reason check from the inbound
                // 35=V path.
                .messageValidationStrategy(MessageValidationStrategy.none())
                .printStartupWarnings(false);
        // T-0257: the market-data library is this engine's only library, so the engine hands each
        // accepted session to it at logon. Before, the engine announced the session and the
        // library requested it; a MarketDataRequest that arrived between the Logon reply and that
        // request was dropped without a reject (the per-logon window), and a client had to send
        // it again. `market.artio.market-data.sole-library=false` restores the old way, for the
        // in-JVM test harness only: its market-data clients initiate their sessions through this
        // engine, as a second library, which sole-library mode refuses.
        if (soleLibrary) {
            cfg.initialAcceptedSessionOwner(InitialAcceptedSessionOwner.SOLE_LIBRARY);
        }
        // T-0199: library streams are configurable so co-resident MD engines
        // on one MediaDriver (Topology C primary + relay) don't cross-talk.
        cfg.inboundLibraryStream(properties.marketData().inboundLibraryStream());
        cfg.outboundLibraryStream(properties.marketData().outboundLibraryStream());

        applyLogonStrategies(cfg, mdLogonAuthStrategy.getIfAvailable(), mdFixtLogonCustomisation.getIfAvailable());
        applyAcceptor(cfg, properties, marketDataProperties.port(), slotProcess, boundPorts);
        applyAeronDirectory(cfg, driver, properties);

        // T-0295: an engine that waits too long to close says so.
        cfg.archiverIdleStrategy(new ArchiverStallReporter("md-engine",
                () -> cfg.aeronContext().aeronDirectoryName()));
        // T-0295: not while another engine's publications are still on its library streams.
        DriverCounters.awaitStreamsFree("md-engine", cfg);
        guard.protect(cfg, "md-engine");
        FixEngine engine = FixEngine.launch(cfg);
        LOG.info("Artio FixEngine launched: logFileDir={} marketDataEnabled={}",
                logDir, properties.marketData().enabled());
        return engine;
    }

    /// T-0034 / ADR-034: the market-data acceptor's FIXT.1.1 Logon handling, where the F-038 plugins
    /// provide it.
    ///
    /// @param cfg the engine's configuration
    /// @param authStrategy the FIXT.1.1 / application-version Logon negotiation (DIA-4 / DIA-5 via
    ///        `SessionDialectResolver`), present when the plugin subsystem is enabled; without it the
    ///        engine keeps Artio's default accept-all authentication
    /// @param fixtCustomisation stamps `DefaultApplVerID` (1137) on the acceptor's FIXT Logon reply
    ///        (Artio's gateway does not populate it, and the FIXT `LogonEncoder` requires it), present
    ///        when a FIXT.1.1 dialect plugin is loaded
    static void applyLogonStrategies(final EngineConfiguration cfg,
            final @Nullable MdLogonAuthenticationStrategy authStrategy,
            final @Nullable MdFixtLogonCustomisationStrategy fixtCustomisation) {
        if (authStrategy != null) {
            cfg.authenticationStrategy(authStrategy);
            LOG.info("Artio MD FixEngine: FIXT.1.1 Logon negotiation strategy registered");
        }
        if (fixtCustomisation != null) {
            cfg.sessionCustomisationStrategy(fixtCustomisation);
            LOG.info("Artio MD FixEngine: FIXT.1.1 acceptor Logon DefaultApplVerID customisation registered");
        }
    }

    /// T-0121: when the market-data Artio path is enabled, binds the engine to the MD port. The port
    /// is `market.market-data.port`, so that test configurations and production deployments don't
    /// have to duplicate it under `market.artio.market-data.port`. Artio's `EngineConfiguration`
    /// binds to one host and port; the other roles have engines of their own.
    ///
    /// @param cfg the engine's configuration
    /// @param properties the Artio settings
    /// @param mdPort the market-data port
    /// @param slotProcess T-0266: the market-data process of a scaled-out layer, bound only while it
    ///        holds a slot; blank otherwise
    /// @param boundPorts where the acceptor's port is reported once bound (T-0270)
    static void applyAcceptor(final EngineConfiguration cfg, final ArtioProperties properties, final int mdPort,
            final String slotProcess, final BoundPorts boundPorts) {
        if (!properties.marketData().enabled()) {
            return;
        }
        boundPorts.planned(BoundPorts.MARKET_DATA, mdPort);
        BoundPorts.requireReportable(BoundPorts.MARKET_DATA, mdPort, slotProcess.isBlank(),
                "a market-data process of a scaled-out layer binds its acceptor only while it holds a slot");
        // T-0270: the port bound (a free one, for 0) is reported for the readiness file.
        cfg.channelSupplierFactory(c -> new PortReportingChannelSupplier(c, boundPorts.listener(
                BoundPorts.MARKET_DATA)));
        if (slotProcess.isBlank()) {
            cfg.bindTo(properties.engine().acceptorBindHost(), mdPort);
            LOG.info("Artio FixEngine binding to MD port: {}:{}",
                    properties.engine().acceptorBindHost(), mdPort);
        } else {
            // T-0266: bound while this process holds a slot. After bindTo, which sets
            // bindAtStartup(true) itself (T-0092).
            SessionArtioLibraryConfiguration.bindLater(cfg, properties.engine().acceptorBindHost(), mdPort);
            LOG.info("Artio FixEngine MD port {}:{} left unbound until market-data process {} holds a slot",
                    properties.engine().acceptorBindHost(), mdPort, slotProcess);
        }
    }

    /// Ties the engine to the embedded driver's aeron directory when present, else to
    /// `market.artio.aeron-directory` when set.
    ///
    /// @param cfg the engine's configuration
    /// @param driver the embedded driver, if any
    /// @param properties the Artio settings
    static void applyAeronDirectory(final EngineConfiguration cfg, final @Nullable MediaDriver driver,
            final ArtioProperties properties) {
        if (driver != null) {
            cfg.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
        } else if (!properties.aeronDirectory().isBlank()) {
            cfg.aeronContext().aeronDirectoryName(properties.aeronDirectory());
        }
    }

    /// Parses the threading-mode string to Aeron's enum, defaulting to SHARED.
    private static ThreadingMode parseThreadingMode(final String value) {
        try {
            return ThreadingMode.valueOf(value);
        } catch (final IllegalArgumentException e) {
            LOG.warn("Unknown media-driver threadingMode='{}' — falling back to SHARED", value);
            return ThreadingMode.SHARED;
        }
    }
}
