/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import javax.sql.DataSource;


import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableMBeanExport;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jmx.support.RegistrationPolicy;

import com.soliscode.market.admin.AdminApiKeyFilter;
import com.soliscode.market.admin.AdminAuditSink;
import com.soliscode.market.admin.AdminCommandLogger;
import com.soliscode.market.admin.AdminCommandRateLimiter;
import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.AdminCorrelationIdGenerator;
import com.soliscode.market.admin.AdminHealthAggregator;
import com.soliscode.market.admin.AdminIdempotencyEnforcer;
import com.soliscode.market.admin.AdminInstrumentResolver;
import com.soliscode.market.admin.AdminRestController;
import com.soliscode.market.admin.AdminStartupChecker;
import com.soliscode.market.admin.SimpleAdminResponse;
import com.soliscode.market.admin.auth.AdminCredentialsStore;
import com.soliscode.market.admin.config.AdminConfigRestController;
import com.soliscode.market.admin.instrument.AdminInstrumentGroupRestController;
import com.soliscode.market.admin.instrument.AdminInstrumentRestController;
import com.soliscode.market.admin.jmx.InstrumentMBean;
import com.soliscode.market.admin.jmx.MembershipMBean;
import com.soliscode.market.admin.jmx.SystemConfigMBean;
import com.soliscode.market.admin.membership.AdminMembershipRestController;
import com.soliscode.market.admin.response.AdminResponseConverter;
import com.soliscode.market.admin.rfq.AdminRfqRestController;
import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.session.AdminCommandHandler;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.SessionAdminCommandHandler;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminTransport;
import com.soliscode.market.transport.admin.InProcessAdminTransport;

import io.micrometer.core.instrument.MeterRegistry;

/// Wires all market-admin beans.
///
/// In Topology A, all four transport slots (sequencer, session, matching, marketData)
/// use `InProcessAdminTransport` backed by the appropriate in-process handler.
/// In Topology B/C the transports would be `SocketAdminTransport` (not yet implemented).
@Configuration
@Profile({"admin-active", "admin-standby"})
@ConditionalOnProperty(
        name = "market.admin.enabled",
        havingValue = "true",
        matchIfMissing = true)
@EnableMBeanExport(registration = RegistrationPolicy.REPLACE_EXISTING)
public class AdminConfiguration {

    /// Creates admin configuration.
    public AdminConfiguration() {}

    /// Creates the correlation ID generator for admin commands.
    ///
    /// @return correlation ID generator
    @Bean
    public AdminCorrelationIdGenerator adminCorrelationIdGenerator() {
        return new AdminCorrelationIdGenerator();
    }

    /// Creates the admin command audit logger.
    ///
    /// @return command logger
    @Bean
    public AdminCommandLogger adminCommandLogger() {
        return new AdminCommandLogger();
    }

    /// Creates the rate limiter for admin commands.
    ///
    /// @param admin admin properties
    /// @return rate limiter
    @Bean
    public AdminCommandRateLimiter adminCommandRateLimiter(final AdminProperties admin) {
        int rateLimit = admin.commandRateLimit() > 0 ? admin.commandRateLimit() : 20;
        return new AdminCommandRateLimiter(rateLimit);
    }

    /// Creates the idempotency enforcer for admin commands.
    ///
    /// @return idempotency enforcer
    @Bean
    public AdminIdempotencyEnforcer adminIdempotencyEnforcer() {
        return new AdminIdempotencyEnforcer();
    }

    /// Creates the admin response converter.
    ///
    /// @return response converter
    @Bean
    public AdminResponseConverter adminResponseConverter() {
        return new AdminResponseConverter();
    }

    /// Creates the instrument resolver for admin symbol-to-ID lookups.
    ///
    /// Reads from `InstrumentService` so that instruments added at runtime
    /// (via REST or JDBC bootstrap) are visible to admin command handlers.
    ///
    /// @param instrumentService live instrument service
    /// @return instrument resolver
    @Bean
    public AdminInstrumentResolver adminInstrumentResolver(
            final InstrumentService instrumentService) {
        // Live: the instrument boot seed is not ordered before this bean (T-0190).
        return new AdminInstrumentResolver(() -> instrumentService.allInstruments()
                .stream()
                .map(i -> new AdminInstrumentResolver.InstrumentEntry(i.symbol(), i.id()))
                .collect(Collectors.toList()));
    }

    /// Session-layer admin command handler -- handles BLOCK_TARGET, kill-switch, etc.
    ///
    /// @param killSwitchRegistry kill switch registry
    /// @param sessionAdminCommandHandler session admin command handler
    /// @param sessionRegistry participant registry
    /// @return admin command handler
    @Bean
    public AdminCommandHandler sessionLayerAdminCommandHandler(
            final KillSwitchRegistry killSwitchRegistry,
            final SessionAdminCommandHandler sessionAdminCommandHandler,
            final SessionRegistry sessionRegistry) {
        return new AdminCommandHandler(
                killSwitchRegistry,
                sessionAdminCommandHandler,
                sessionRegistry);
    }

    /// Topology A: in-process admin transport backed directly by the session handler.
    ///
    /// @param sessionLayerAdminCommandHandler session-layer command handler
    /// @return session admin transport
    @Bean
    public AdminTransport sessionAdminTransport(final AdminCommandHandler sessionLayerAdminCommandHandler) {
        return new InProcessAdminTransport("session", sessionLayerAdminCommandHandler);
    }

    /// Sequencer admin transport: turns the admin commands that change matching state (instrument
    /// transitions, kill switches, unblocks) into sequenced matching commands (T-0190, see
    /// [SequencerAdminCommandHandler]); other sequencer commands (bust / correct / config) go to
    /// the matching-layer [com.soliscode.market.matching.AdminCommandProcessor].
    ///
    /// @param adminCommandProcessor matching-layer admin command processor
    /// @param sessionTradingStateCache session trading state cache
    /// @param instrumentsProps instrument catalog properties
    /// @param matchingTransport the session-side matching transport
    /// @param tradingSessions the schedules: a resume goes to the state they give for the moment
    ///        (T-0250)
    /// @param venueClock the venue clock
    /// @param venueCommands T-0523: the gateway's venue command sender, where this process is a gateway
    /// @return sequencer admin transport
    @Bean
    public static AdminTransport sequencerAdminTransport(
            final AdminCommandProcessor adminCommandProcessor,
            final SessionTradingStateCache sessionTradingStateCache,
            final InstrumentsProperties instrumentsProps,
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final ObjectProvider<TradingSessions> tradingSessions,
            final ObjectProvider<VenueClock> venueClock,
            final ObjectProvider<VenueCommandSender> venueCommands) {
        List<Integer> instrumentIds = EndOfDayConfiguration.instrumentIds(instrumentsProps);
        SequencerAdminCommandHandler handler = new SequencerAdminCommandHandler(
                adminCommandProcessor, sessionTradingStateCache, instrumentIds, matchingTransport);
        // T-0523 (ADR 061, section 5): a gateway's venue command sender, where this process is a gateway
        handler.setVenueCommands(venueCommands.getIfAvailable());
        TradingSessions sessions = tradingSessions.getIfAvailable();
        VenueClock clock = venueClock.getIfAvailable();
        if (sessions != null && clock != null) {
            handler.setSchedule(sessions, clock);
        }
        return new InProcessAdminTransport("sequencer", handler);
    }

    /// Matching admin transport — read-only queries (commandTypes 20–22). State mutations go
    /// through the sequencer transport above.
    ///
    /// T-0190: `QUERY_INSTRUMENT_STATE` answers from the session-layer trading-state cache, which
    /// follows the matching layer's `PHASE_CHANGE` events (and is updated synchronously by admin
    /// transitions): `{"instrumentId":..,"tradingState":..,"subPhase":..,"halted":..,
    /// "suspended":..,"auction":..}`. The book and all-instruments queries still return an empty
    /// OK payload.
    ///
    /// @param sessionTradingStateCache session trading state cache
    /// @return matching admin transport
    @Bean
    public AdminTransport matchingAdminTransport(final SessionTradingStateCache sessionTradingStateCache) {
        return new InProcessAdminTransport("matching", command -> matchingQuery(sessionTradingStateCache, command));
    }

    /// The matching admin transport's answer ([#matchingAdminTransport]): an instrument's state for
    /// `QUERY_INSTRUMENT_STATE`, an empty OK otherwise.
    ///
    /// @param sessionTradingStateCache session trading state cache
    /// @param command the query
    /// @return the answer
    static AdminResponse matchingQuery(final SessionTradingStateCache sessionTradingStateCache,
            final AdminCommand command) {
        if (command.commandType() != AdminCommandType.QUERY_INSTRUMENT_STATE.wireValue()) {
            return SimpleAdminResponse.ok(command.correlationId(), 0L);
        }
        int instrumentId = command.instrumentId();
        TradingState state = sessionTradingStateCache.getState(instrumentId);
        AuctionSubPhase subPhase = sessionTradingStateCache.getSubPhase(instrumentId);
        boolean auction = state == TradingState.OPENING_AUCTION
                || state == TradingState.INTRADAY_AUCTION
                || state == TradingState.CLOSING_AUCTION;
        return new SimpleAdminResponse(0, command.correlationId(), 0L,
                "{\"instrumentId\":" + instrumentId
                + ",\"tradingState\":\"" + state + "\""
                + ",\"subPhase\":\"" + subPhase + "\""
                + ",\"halted\":" + (state == TradingState.HALTED)
                + ",\"suspended\":" + (state == TradingState.SUSPENDED)
                + ",\"auction\":" + auction + "}");
    }

    /// Topology A: market-data admin transport -- no-op.
    ///
    /// @return market data admin transport
    @Bean
    public AdminTransport marketDataAdminTransport() {
        return new InProcessAdminTransport("marketData", command -> {
            return SimpleAdminResponse.ok(0L, 0L);
        });
    }

    /// Creates the health aggregator that polls all admin transports.
    ///
    /// @param sequencerAdminTransport sequencer transport
    /// @param sessionAdminTransport session transport
    /// @param matchingAdminTransport matching transport
    /// @param marketDataAdminTransport market data transport
    /// @param admin admin properties
    /// @return health aggregator
    @Bean
    public AdminHealthAggregator adminHealthAggregator(
            final @Qualifier("sequencerAdminTransport") AdminTransport sequencerAdminTransport,
            final @Qualifier("sessionAdminTransport") AdminTransport sessionAdminTransport,
            final @Qualifier("matchingAdminTransport") AdminTransport matchingAdminTransport,
            final @Qualifier("marketDataAdminTransport") AdminTransport marketDataAdminTransport,
            final AdminProperties admin) {
        long timeoutMs = admin.transport() != null
                ? admin.transport().timeoutMs()
                : AdminProperties.AdminTransportConfig.DEFAULT_TIMEOUT_MS;
        return new AdminHealthAggregator(
                sequencerAdminTransport,
                sessionAdminTransport,
                matchingAdminTransport,
                marketDataAdminTransport,
                timeoutMs);
    }

    /// Creates the command router that dispatches admin commands to transports.
    ///
    /// @param sequencerAdminTransport sequencer transport
    /// @param sessionAdminTransport session transport
    /// @param matchingAdminTransport matching transport
    /// @param marketDataAdminTransport market data transport
    /// @param adminCommandLogger command logger
    /// @param adminHealthAggregator health aggregator
    /// @param adminCorrelationIdGenerator correlation ID generator
    /// @param broadcastChannel the admin broadcast, when this process has one
    /// @param broadcastMode `market.admin.broadcast.mode` (PRIMARY writes the broadcast)
    /// @param environment the active profiles (`admin-active` writes the role-driven broadcast)
    /// @param venueJavaClock the venue clock, which stamps the audit records (T-0218)
    /// @param endOfDayRun the end-of-day run, where this process hosts the session layer: the
    ///        target of `END_OF_DAY` (T-0238)
    /// @return command router
    @Bean
    public AdminCommandRouter adminCommandRouter(
            final @Qualifier("sequencerAdminTransport") AdminTransport sequencerAdminTransport,
            final @Qualifier("sessionAdminTransport") AdminTransport sessionAdminTransport,
            final @Qualifier("matchingAdminTransport") AdminTransport matchingAdminTransport,
            final @Qualifier("marketDataAdminTransport") AdminTransport marketDataAdminTransport,
            final AdminCommandLogger adminCommandLogger,
            final AdminHealthAggregator adminHealthAggregator,
            final AdminCorrelationIdGenerator adminCorrelationIdGenerator,
            final ObjectProvider<AdminBroadcastChannel> broadcastChannel,
            final @Value("${market.admin.broadcast.mode:}") String broadcastMode,
            final Environment environment,
            final Clock venueJavaClock,
            final ObjectProvider<EndOfDayRun> endOfDayRun) {
        AdminCommandRouter router = new AdminCommandRouter(
                sequencerAdminTransport,
                sessionAdminTransport,
                matchingAdminTransport,
                marketDataAdminTransport,
                adminCommandLogger,
                adminHealthAggregator,
                adminCorrelationIdGenerator,
                adminAuditSink(broadcastChannel.getIfAvailable(), broadcastMode, environment, venueJavaClock));
        // T-0238: END_OF_DAY goes to the end-of-day run, where this process hosts the session layer.
        endOfDayRun.ifAvailable(run -> router.setEndOfDayTransport(new EndOfDayAdminTransport(run)));
        return router;
    }

    /// T-0192: the router records every admin mutation on the admin broadcast (`ADMIN_AUDIT`) when
    /// this process writes it — `broadcast.mode=PRIMARY`, or the role-driven `admin-active` — and
    /// records nothing otherwise (no broadcast, or a tailing reader such as `admin-standby`).
    static AdminAuditSink adminAuditSink(final @Nullable AdminBroadcastChannel channel, final String broadcastMode,
            final Environment environment, final Clock clock) {
        boolean writer = "PRIMARY".equals(broadcastMode)
                || Arrays.asList(environment.getActiveProfiles()).contains("admin-active");
        return channel != null && writer ? new BroadcastAdminAuditSink(channel, clock)
                : AdminAuditSink.NONE;
    }

    /// Creates the REST controller for admin endpoints.
    ///
    /// @param adminCommandRouter command router
    /// @param adminInstrumentResolver instrument resolver
    /// @param adminResponseConverter response converter
    /// @param adminCorrelationIdGenerator correlation ID generator
    /// @param sessionRegistry the session registry the session-layer admin handler acts on; resolves
    ///        a participant CompID in the path to its live session id (T-0193)
    /// @return REST controller
    @Bean
    public AdminRestController adminRestController(
            final AdminCommandRouter adminCommandRouter,
            final AdminInstrumentResolver adminInstrumentResolver,
            final AdminResponseConverter adminResponseConverter,
            final AdminCorrelationIdGenerator adminCorrelationIdGenerator,
            final SessionRegistry sessionRegistry) {
        return new AdminRestController(
                adminCommandRouter,
                adminInstrumentResolver,
                adminResponseConverter,
                adminCorrelationIdGenerator,
                sessionRegistry::sessionIdForCompId);
    }

    /// Typed-key admin REST controller (Feature 031 Phase 2). Wires
    /// `GET/PUT/DELETE /admin/config/{key}` onto the `SystemConfigService` bean.
    /// Explicit `@Bean` registration is required because `market-admin` is not
    /// component-scanned from the primary Spring context (`@SpringBootApplication`
    /// on `MarketApplication` only scans `com.soliscode.market.app.*`).
    ///
    /// Phase 6: injects `MeterRegistry` so the controller can record
    /// `admin.config.mutations` counters tagged by key and outcome.
    ///
    /// @param systemConfigService the typed-key service
    /// @param meterRegistry       Micrometer registry for mutation counters
    /// @return Spring-registered REST controller
    @Bean
    public AdminConfigRestController adminConfigRestController(
            final SystemConfigService systemConfigService,
            final MeterRegistry meterRegistry) {
        return new AdminConfigRestController(systemConfigService, meterRegistry);
    }

    /// Admin REST controller for firm + account CRUD (Feature 031 Phase 3b.2).
    /// Wires `POST/PATCH/DELETE` endpoints under `/admin/firms/*` and
    /// `/admin/accounts/*`.
    ///
    /// @param membershipService the firm/account entity service
    /// @return Spring-registered REST controller
    @Bean
    public AdminMembershipRestController adminMembershipRestController(
            final MembershipService membershipService) {
        return new AdminMembershipRestController(membershipService);
    }

    /// Admin REST controller for instrument CRUD + halt/resume/suspend (Feature 031 Phase 5).
    /// Wires `POST/PATCH` endpoints under `/admin/instruments/*`.
    ///
    /// @param instrumentService the instrument entity service
    /// @return Spring-registered REST controller
    @Bean
    public AdminInstrumentRestController adminInstrumentRestController(
            final InstrumentService instrumentService) {
        return new AdminInstrumentRestController(instrumentService);
    }

    /// Read-only admin REST controller for instrument groups (T-0189): `GET /admin/instrument-groups`
    /// and `GET /admin/instrument-groups/{groupId}`, used by the market event feed's cold-start
    /// snapshot (ADR-037 §4).
    ///
    /// @param instrumentGroupService the instrument-group service
    /// @return Spring-registered REST controller
    @Bean
    public AdminInstrumentGroupRestController adminInstrumentGroupRestController(
            final InstrumentGroupService instrumentGroupService) {
        return new AdminInstrumentGroupRestController(instrumentGroupService);
    }

    /// T-0309 (RQ-9): the RFQ best-execution records, `GET /admin/rfq/{rfqId}/best-execution` and
    /// `GET /admin/rfq/best-execution?date=`. The reader is wired with the admin API, not with the
    /// recorder, and chooses its store exactly as the recorder does ([AuditStores]), so the admin
    /// process reads the store whichever process writes it.
    ///
    /// @param persistence persistence properties, where there are some
    /// @param dataSource the venue's database, where there is one
    /// @param eod end-of-day properties (the audit directory)
    /// @return Spring-registered REST controller
    @Bean
    public AdminRfqRestController adminRfqRestController(final ObjectProvider<PersistenceProperties> persistence,
                                                         final ObjectProvider<DataSource> dataSource,
                                                         final EodProperties eod) {
        return new AdminRfqRestController(AuditStores.bestExecutionRecords(persistence.getIfAvailable(),
                dataSource.getIfAvailable(), eod));
    }

    /// Creates the startup checker that verifies admin transport connectivity.
    ///
    /// @param sessionAdminTransport session transport
    /// @param adminCorrelationIdGenerator correlation ID generator
    /// @return startup checker
    @Bean(initMethod = "check")
    public AdminStartupChecker adminStartupChecker(
            final @Qualifier("sessionAdminTransport") AdminTransport sessionAdminTransport,
            final AdminCorrelationIdGenerator adminCorrelationIdGenerator) {
        return new AdminStartupChecker(sessionAdminTransport, adminCorrelationIdGenerator);
    }

    /// API key filter for the admin REST endpoints. Only created when
    /// either an `api-key` or `credentials-path` is configured; absent
    /// both, the filter is not registered and all admin REST requests
    /// pass through unauthenticated.
    ///
    /// Feature 031 Phase 3: prefers `market.admin.rest.credentials-path`
    /// when set (multi-user YAML file); falls back to the single-user
    /// Phase 2 `api-key` + `principal-name` + `roles` fields otherwise.
    ///
    /// @param admin admin properties
    /// @return filter registration bean
    @Bean
    @ConditionalOnExpression(
            "!'${market.admin.rest.api-key:}'.isEmpty()"
            + " or !'${market.admin.rest.credentials-path:}'.isEmpty()")
    public FilterRegistrationBean<AdminApiKeyFilter> adminApiKeyFilter(final AdminProperties admin) {
        AdminCredentialsStore store = buildCredentialsStore(admin);
        var registration = new FilterRegistrationBean<>(new AdminApiKeyFilter(store));
        registration.addUrlPatterns("/admin/*");
        registration.setOrder(1);
        return registration;
    }

    static AdminCredentialsStore buildCredentialsStore(final AdminProperties admin) {
        AdminProperties.AdminRest rest = admin.rest();
        if (rest == null) {
            return AdminCredentialsStore.singleUser("", "", List.of());
        }
        String path = rest.credentialsPath();
        if (path != null && !path.isBlank()) {
            try {
                return AdminCredentialsStore.loadFromFile(Path.of(path));
            } catch (final IOException ex) {
                throw new IllegalStateException(
                        "failed to load admin credentials file: " + path, ex);
            }
        }
        return AdminCredentialsStore.singleUser(
                rest.principalName(),
                rest.apiKey(),
                rest.roles());
    }

    /// JMX MBean for runtime config inspection and mutation.
    ///
    /// @param systemConfigService the config service to expose
    /// @return config MBean
    @Bean
    public SystemConfigMBean systemConfigMBean(final SystemConfigService systemConfigService) {
        return new SystemConfigMBean(systemConfigService);
    }

    /// JMX MBean for membership (firms, accounts, sessions) inspection and firm suspension.
    ///
    /// @param membershipService the membership service to expose
    /// @return membership MBean
    @Bean
    public MembershipMBean membershipMBean(final MembershipService membershipService) {
        return new MembershipMBean(membershipService);
    }

    /// JMX MBean for instrument inspection and halt/resume/suspend.
    ///
    /// @param instrumentService the instrument service to expose
    /// @return instrument MBean
    @Bean
    public InstrumentMBean instrumentMBean(final InstrumentService instrumentService) {
        return new InstrumentMBean(instrumentService);
    }
}
