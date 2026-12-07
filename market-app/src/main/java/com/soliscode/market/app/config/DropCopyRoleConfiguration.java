/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.ArtioTradeCaptureReportBuilder;
import com.soliscode.market.session.AuthFailureThrottler;
import com.soliscode.market.session.DropCopyService;
import com.soliscode.market.session.DropCopySessionHandler;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.PasswordAuthenticator;
import com.soliscode.market.session.SessionRegistry;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;

/// T-0606 (ADR 064, section 2): the drop-copy role, a process of its own (profile `drop-copy`), one instance of a
/// partition of the venue's firms. It runs the drop-copy port (an Artio engine and library whose sessions
/// [DropCopySessionHandler] takes), membership and reference data, and one reader of every shard's recorded output
/// ([DropCopyRoleReader]) that feeds [DropCopyService]. It has no order-entry session and no gateway bean.
///
/// Settings (`market.drop-copy.*`, which the orchestrator gives): `partition`, `firms`, `replay-endpoint`
/// (required: where the members' archives send its replays), `archive-response-endpoint`, `egress-endpoint`,
/// `aeron-dir`, `port`, and the window and recovery settings of [DropCopyProperties]; the shards' ingress endpoints
/// as a gateway has them (`market.transport.matching-channel.cluster.[shard-n.]ingress-endpoints`, `.shards`).
/// It accepts Logons, and is ready, once its reader has caught up with every shard.
@Configuration
@Profile("drop-copy")
public class DropCopyRoleConfiguration {

    private static final String PREFIX = "market.drop-copy.";

    /// Creates the configuration.
    public DropCopyRoleConfiguration() {
    }

    /// The trading dates, as a gateway has them.
    ///
    /// @param instrumentsProps the instruments' schedules
    /// @param tradingSchedule the venue's time zone
    /// @param tradingCalendar the trading calendar
    /// @return the trading dates
    @Bean
    public TradingSessions dropCopyTradingSessions(final InstrumentsProperties instrumentsProps,
            final TradingScheduleProperties tradingSchedule, final TradingCalendar tradingCalendar) {
        return SessionConfiguration.tradingSessionsOf(instrumentsProps, tradingSchedule, tradingCalendar);
    }

    /// The builder of each report.
    ///
    /// @param instruments the instruments
    /// @param dates the trading dates
    /// @param orderBookTrdSubType TrdSubType of an order-book trade
    /// @param rfqTrdSubType TrdSubType of an RFQ trade
    /// @return the builder
    @Bean
    public ArtioTradeCaptureReportBuilder dropCopyReportBuilder(final InstrumentService instruments,
            final TradingSessions dates,
            final @Value("${market.drop-copy.trd-sub-type.order-book:1}") int orderBookTrdSubType,
            final @Value("${market.drop-copy.trd-sub-type.rfq:2}") int rfqTrdSubType) {
        return DropCopyConfiguration.builder(instruments, dates, orderBookTrdSubType, rfqTrdSubType);
    }

    /// Drop copy's reports and sessions.
    ///
    /// @param dropCopy the settings
    /// @param builder the builder
    /// @param membership account names
    /// @param instruments the instruments
    /// @param clock the venue clock
    /// @param dates the trading dates
    /// @return the service, its sender thread started with the context
    @Bean(initMethod = "start", destroyMethod = "stop")
    public DropCopyService dropCopyRoleService(final DropCopyProperties dropCopy,
            final ArtioTradeCaptureReportBuilder builder, final ObjectProvider<MembershipService> membership,
            final InstrumentService instruments, final VenueClock clock, final TradingSessions dates) {
        // ADR 064, section 3: the partition keeps only its firms' trades.
        return DropCopyConfiguration.service(dropCopy, builder, membership.getIfAvailable(), instruments, clock, dates,
                firms(dropCopy));
    }

    /// The reader of every shard's output.
    ///
    /// @param environment the settings
    /// @param service drop copy
    /// @param properties Artio's settings, for the media driver
    /// @param mediaDriver the embedded driver, or `null`
    /// @return the reader, started with the context
    @Bean(initMethod = "start", destroyMethod = "close")
    public DropCopyRoleReader dropCopyRoleReader(final Environment environment, final DropCopyService service,
            final ArtioProperties properties, final @Autowired(required = false) @Nullable MediaDriver mediaDriver) {
        // The media driver its Artio engine uses: the embedded one, market.artio.aeron-directory, or Aeron's default.
        String aeronDirectory = environment.getProperty(PREFIX + "aeron-dir",
                SessionArtioLibraryConfiguration.aeronDirectory(properties, mediaDriver));
        OutputFollower.Settings settings = ClusterSettlementSources.settings(environment, aeronDirectory, PREFIX,
                "the drop-copy role");
        OutputFollower.ForkList forks = OutputFollower.ForkList.parse(
                environment.getProperty("market.output.resume-after-fork", ""));
        return new DropCopyRoleReader(settings, forks, service.pairer());
    }

    /// The partition's sessions.
    ///
    /// @param dropCopy the settings: the partition's firms
    /// @param registry the configured sessions
    /// @param service drop copy
    /// @param reader the reader, whose catching up gates Logons
    /// @return the handler
    @Bean
    public DropCopySessionHandler dropCopySessionHandler(final DropCopyProperties dropCopy,
            final SessionRegistry registry, final DropCopyService service, final DropCopyRoleReader reader) {
        return new DropCopySessionHandler(registry, firms(dropCopy), service, reader::caughtUp);
    }

    /// The drop-copy port's engine.
    ///
    /// @param properties Artio's settings
    /// @param dropCopy the port
    /// @param passwords FIX passwords
    /// @param throttler failed-logon throttling
    /// @param registry the configured sessions: only a drop-copy one may log on
    /// @param mediaDriver an embedded driver, or `null`
    /// @param tempArtifacts the engine's temporary files
    /// @param guard stops the process if the Aeron client terminates
    /// @param boundPorts where the port is reported once bound
    /// @param environment whether the port is given
    /// @return the engine, bound once the library is connected
    @Bean(name = "artioDcEngine", destroyMethod = "")
    public FixEngine dropCopyRoleEngine(final ArtioProperties properties, final DropCopyProperties dropCopy,
            final PasswordAuthenticator passwords, final AuthFailureThrottler throttler,
            final SessionRegistry registry, final @Autowired(required = false) @Nullable MediaDriver mediaDriver,
            final ArtioTempArtifacts tempArtifacts, final AeronClientTerminationGuard guard,
            final BoundPorts boundPorts, final Environment environment) {
        OrderEntryAuthenticationStrategy credentials = new OrderEntryAuthenticationStrategy(passwords, throttler);
        int port = environment.containsProperty(BoundPorts.DROP_COPY) || dropCopy.port() > 0
                ? dropCopy.port() : properties.session().dropCopyPort();
        boundPorts.planned(BoundPorts.DROP_COPY, port);
        return SessionArtioLibraryConfiguration.launchEngine("dc", properties.engine().acceptorBindHost(), port,
                SessionArtioLibraryConfiguration.aeronDirectory(properties, mediaDriver), credentials,
                new DropCopyLogonAuthenticationStrategy(credentials,
                        SessionArtioLibraryConfiguration.dropCopySessions(registry)),
                SessionArtioLibraryConfiguration.DC_INBOUND_STREAM_ID,
                SessionArtioLibraryConfiguration.DC_OUTBOUND_STREAM_ID, tempArtifacts, guard, null, null, null, null,
                boundPorts.listener(BoundPorts.DROP_COPY));
    }

    /// The drop-copy port's library.
    ///
    /// @param engine the engine
    /// @param handler the sessions' handler
    /// @param guard stops the process if the Aeron client terminates
    /// @param tempArtifacts the library's monitoring file
    /// @return the library
    @Bean(name = "artioDcLibrary", destroyMethod = "")
    public FixLibrary dropCopyRoleLibrary(@Qualifier("artioDcEngine") final FixEngine engine,
            final DropCopySessionHandler handler, final AeronClientTerminationGuard guard,
            final ArtioTempArtifacts tempArtifacts) {
        return SessionArtioLibraryConfiguration.connectLibrary("dc", engine, handler, tempArtifacts,
                SessionArtioLibraryConfiguration.DC_INBOUND_STREAM_ID,
                SessionArtioLibraryConfiguration.DC_OUTBOUND_STREAM_ID, guard, null, null, null, null, null);
    }

    /// The library's poller.
    ///
    /// @param library the library
    /// @param properties the idle park
    /// @param guard stops the process if the Aeron client terminates
    /// @return the poller
    @Bean(initMethod = "start", destroyMethod = "stop")
    public MdArtioLibraryConfiguration.LibraryPoller dropCopyRoleLibraryPoller(
            @Qualifier("artioDcLibrary") final FixLibrary library, final ArtioProperties properties,
            final AeronClientTerminationGuard guard) {
        return new MdArtioLibraryConfiguration.LibraryPoller(library, properties.session().libraryPollIdleMs())
                .guardedBy(guard, "dc-library");
    }

    /// Binds the port once the library is connected.
    ///
    /// @param engine the engine
    /// @param library the library
    /// @param poller the poller (orders this bean after it)
    /// @return the binder
    @Bean(initMethod = "bindWhenLibraryConnected")
    public SessionArtioLibraryConfiguration.EngineBinder dropCopyRoleEngineBinder(
            @Qualifier("artioDcEngine") final FixEngine engine, @Qualifier("artioDcLibrary") final FixLibrary library,
            final MdArtioLibraryConfiguration.LibraryPoller poller) {
        return new SessionArtioLibraryConfiguration.EngineBinder("dc", engine, library);
    }

    /// The partition's firms, checked: at least one, and never firm 0.
    ///
    /// @param dropCopy the settings
    /// @return the firms
    static Set<Integer> firms(final DropCopyProperties dropCopy) {
        List<Integer> firms = dropCopy.firms();
        if (firms == null || firms.isEmpty()) {
            throw new IllegalStateException("The drop-copy role requires market.drop-copy.firms: the firms its "
                    + "partition (" + dropCopy.partition() + ") serves");
        }
        if (firms.contains(0)) {
            throw new IllegalStateException("market.drop-copy.firms must not hold firm 0 (sessions with no firm): their"
                    + " reports would mix unrelated clients");
        }
        return Set.copyOf(firms);
    }
}
