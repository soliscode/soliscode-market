package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableMBeanExport;
import org.springframework.context.annotation.Profile;
import org.springframework.jmx.support.RegistrationPolicy;

import com.soliscode.market.admin.AdminApiKeyFilter;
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
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.session.AdminCommandHandler;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.SessionAdminCommandHandler;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionTradingStateCache;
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
        List<AdminInstrumentResolver.InstrumentEntry> entries = instrumentService.allInstruments()
                .stream()
                .map(i -> new AdminInstrumentResolver.InstrumentEntry(i.symbol(), i.id()))
                .collect(Collectors.toList());
        return new AdminInstrumentResolver(entries);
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

    /// Topology A: sequencer admin transport — forwards instrument state-transition
    /// commands (HALT, RESUME, SUSPEND, etc.) to the matching-layer
    /// [com.soliscode.market.matching.AdminCommandProcessor] and mirrors
    /// the state change to the session-layer
    /// [com.soliscode.market.session.SessionTradingStateCache].
    ///
    /// In Topology B/C this would be a SocketAdminTransport that writes to the
    /// sequencer command log. In Topology A the sequencer is embedded and the
    /// command is applied directly.
    ///
    /// Phase C.1 of `docs/implementation-gap-plan.md` replaced the
    /// previous no-op lambda that discarded every command.
    ///
    /// @param adminCommandProcessor matching-layer admin command processor
    /// @param sessionTradingStateCache session trading state cache
    /// @param instrumentsProps instrument catalog properties
    /// @return sequencer admin transport
    @Bean
    public static AdminTransport sequencerAdminTransport(
            final AdminCommandProcessor adminCommandProcessor,
            final SessionTradingStateCache sessionTradingStateCache,
            final InstrumentsProperties instrumentsProps) {
        return new InProcessAdminTransport("sequencer", command -> {
            // Dispatch to the matching-layer admin processor.
            adminCommandProcessor.onCommand(0L, command);

            /// Mirror the state change to the session-layer cache so
            /// PreTradeValidator sees it on the next order.
            int instrumentId = command.instrumentId();
            TradingState targetState =
                    resolveAdminTargetState(command.commandType());
            if (targetState != null) {
                if (instrumentId == -1) {
                    if (instrumentsProps.instruments() != null) {
                        instrumentsProps.instruments().forEach(cfg ->
                                sessionTradingStateCache.setState(cfg.id(), targetState));
                    }
                } else {
                    sessionTradingStateCache.setState(instrumentId, targetState);
                }
            }

            return SimpleAdminResponse.ok(
                    command.correlationId(), 0L);
        });
    }

    /// Topology A: matching admin transport — handles read-only matching queries
    /// (commandTypes 20–22: QUERY_INSTRUMENT_STATE, QUERY_INSTRUMENT_BOOK,
    /// QUERY_ALL_INSTRUMENTS). State-mutation commands (HALT, RESUME, etc.)
    /// route through the sequencer transport above, not this one.
    ///
    /// Still a no-op for queries -- returning empty STATUS_OK payloads.
    /// Wiring real query responses is deferred until the matching-layer admin
    /// query handler is implemented.
    ///
    /// @return matching admin transport
    @Bean
    public AdminTransport matchingAdminTransport() {
        return new InProcessAdminTransport("matching", command -> {
            return SimpleAdminResponse.ok(
                    command.correlationId(), 0L);
        });
    }

    private static @Nullable TradingState resolveAdminTargetState(final int wireValue) {
        // Mirror of AdminCommandProcessor.resolveTargetState — maps wire values
        // to TradingState for the six instrument state-mutation command types.
        return switch (wireValue) {
            case 1  -> TradingState.HALTED;          // HALT_INSTRUMENT
            case 2  -> TradingState.CONTINUOUS;      // RESUME_INSTRUMENT
            case 3  -> TradingState.OPENING_AUCTION; // RESUME_INSTRUMENT_AUCTION
            case 4  -> TradingState.SUSPENDED;       // SUSPEND_INSTRUMENT
            case 5  -> TradingState.CONTINUOUS;      // UNSUSPEND_INSTRUMENT
            case 6  -> TradingState.INTRADAY_AUCTION; // TRIGGER_INTRADAY_AUCTION
            default -> null; // kill-switch, bust/correction, query — no state change
        };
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
                : 5000L;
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
    /// @return command router
    @Bean
    public AdminCommandRouter adminCommandRouter(
            final @Qualifier("sequencerAdminTransport") AdminTransport sequencerAdminTransport,
            final @Qualifier("sessionAdminTransport") AdminTransport sessionAdminTransport,
            final @Qualifier("matchingAdminTransport") AdminTransport matchingAdminTransport,
            final @Qualifier("marketDataAdminTransport") AdminTransport marketDataAdminTransport,
            final AdminCommandLogger adminCommandLogger,
            final AdminHealthAggregator adminHealthAggregator,
            final AdminCorrelationIdGenerator adminCorrelationIdGenerator) {
        return new AdminCommandRouter(
                sequencerAdminTransport,
                sessionAdminTransport,
                matchingAdminTransport,
                marketDataAdminTransport,
                adminCommandLogger,
                adminHealthAggregator,
                adminCorrelationIdGenerator);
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

    private static AdminCredentialsStore buildCredentialsStore(final AdminProperties admin) {
        AdminProperties.AdminRest rest = admin.rest();
        if (rest == null) {
            return AdminCredentialsStore.singleUser("", "", List.of());
        }
        String path = rest.credentialsPath();
        if (path != null && !path.isBlank()) {
            try {
                return AdminCredentialsStore.loadFromFile(Path.of(path));
            } catch (IOException ex) {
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
