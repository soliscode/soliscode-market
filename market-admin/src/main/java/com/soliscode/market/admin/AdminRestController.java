/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.soliscode.market.admin.response.AdminResponseConverter;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.Principal;

/// Spring @RestController implementing all /admin/** REST endpoints.
///
/// This is the sole class in market-admin that carries Spring annotations
/// (@RestController, @RequestMapping, @PostMapping, @GetMapping). All other
/// classes are annotation-free POJOs wired by AdminConfiguration in market-app.
///
/// T-0192: every routed command carries the request's actor for the admin audit trail — the
/// `X-Admin-Key` principal set by `AdminApiKeyFilter` (anonymous when no key is configured) — and
/// the operator's reason from the optional `reason` request parameter (`?reason=...`).
///
/// Thread safety: shared-read — stateless; all mutable state is in
/// AdminCommandRouter and its transports.
@RestController
@RequestMapping("/admin")
public class AdminRestController {

    private final AdminCommandRouter router;
    private final AdminInstrumentResolver instrumentResolver;
    private final AdminResponseConverter converter;
    private final AdminCorrelationIdGenerator correlationIdGenerator;
    private final AdminSessionResolver sessionResolver;

    /// Creates the REST controller with all required collaborators.
    ///
    /// @param routerArg routes admin commands to target transports
    /// @param instrumentResolverArg resolves instrument symbols to IDs
    /// @param converterArg converts responses to Spring ResponseEntity
    /// @param correlationIdGeneratorArg generates correlation IDs
    /// @param sessionResolverArg resolves a participant CompID to its live session id (T-0193)
    public AdminRestController(
            final AdminCommandRouter routerArg,
            final AdminInstrumentResolver instrumentResolverArg,
            final AdminResponseConverter converterArg,
            final AdminCorrelationIdGenerator correlationIdGeneratorArg,
            final AdminSessionResolver sessionResolverArg) {
        this.router = routerArg;
        this.instrumentResolver = instrumentResolverArg;
        this.converter = converterArg;
        this.correlationIdGenerator = correlationIdGeneratorArg;
        this.sessionResolver = sessionResolverArg;
    }

    // --- Instrument state-changing endpoints ---

    /// Halts trading for the given instrument.
    ///
    /// @param symbol the instrument symbol
    /// @return response indicating success or failure
    @PostMapping("/instruments/{symbol}/halt")
    public ResponseEntity<?> haltInstrument(final @PathVariable String symbol) {
        return routeInstrumentCommand(symbol, AdminCommandType.HALT_INSTRUMENT, "halt");
    }

    /// Resumes trading for the given instrument.
    ///
    /// @param symbol the instrument symbol
    /// @return response indicating success or failure
    @PostMapping("/instruments/{symbol}/resume")
    public ResponseEntity<?> resumeInstrument(final @PathVariable String symbol) {
        return routeInstrumentCommand(symbol, AdminCommandType.RESUME_INSTRUMENT, "resume");
    }

    /// Resumes trading for the given instrument via an auction.
    ///
    /// @param symbol the instrument symbol
    /// @return response indicating success or failure
    @PostMapping("/instruments/{symbol}/resume-auction")
    public ResponseEntity<?> resumeInstrumentViaAuction(final @PathVariable String symbol) {
        return routeInstrumentCommand(symbol, AdminCommandType.RESUME_INSTRUMENT_AUCTION, "resume-auction");
    }

    /// Suspends the given instrument.
    ///
    /// @param symbol the instrument symbol
    /// @return response indicating success or failure
    @PostMapping("/instruments/{symbol}/suspend")
    public ResponseEntity<?> suspendInstrument(final @PathVariable String symbol) {
        return routeInstrumentCommand(symbol, AdminCommandType.SUSPEND_INSTRUMENT, "suspend");
    }

    /// Unsuspends the given instrument.
    ///
    /// @param symbol the instrument symbol
    /// @return response indicating success or failure
    @PostMapping("/instruments/{symbol}/unsuspend")
    public ResponseEntity<?> unsuspendInstrument(final @PathVariable String symbol) {
        return routeInstrumentCommand(symbol, AdminCommandType.UNSUSPEND_INSTRUMENT, "unsuspend");
    }

    /// Triggers an intraday auction for the given instrument.
    ///
    /// @param symbol the instrument symbol
    /// @return response indicating success or failure
    @PostMapping("/instruments/{symbol}/trigger-auction")
    public ResponseEntity<?> triggerIntradayAuction(final @PathVariable String symbol) {
        return routeInstrumentCommand(symbol, AdminCommandType.TRIGGER_INTRADAY_AUCTION, "trigger-auction");
    }

    // --- End of day ---

    /// Runs the venue's end of day for a business date (T-0238, ADR-040 decision 5): cancels Day
    /// orders in every shard (`CLOSE_DAY`), settles what every shard has closed, and prepares the next trading
    /// day. Once per business date: a second call for the same date changes nothing and says so.
    ///
    /// @param businessDate the business date (`YYYY-MM-DD`); absent for the latest trading day
    ///        that has ended
    /// @return `{"businessDate":…,"outcome":"COMPLETED"|"ALREADY_COMPLETED","detail":…}`, or an
    ///         error if the date cannot be read or the run did not complete
    @PostMapping("/end-of-day")
    public ResponseEntity<?> runEndOfDay(
            final @RequestParam(name = "businessDate", required = false) @Nullable String businessDate) {
        long correlationId = correlationIdGenerator.next();
        long date = 0L;
        if (businessDate != null && !businessDate.isBlank()) {
            try {
                LocalDate parsed = LocalDate.parse(businessDate.trim());
                date = parsed.getYear() * 10_000L + parsed.getMonthValue() * 100L + parsed.getDayOfMonth();
            } catch (final DateTimeParseException e) {
                return converter.toResponseEntity(SimpleAdminResponse.badRequest(correlationId,
                        "businessDate '" + businessDate + "' is not a date (YYYY-MM-DD)"), "end-of-day", null);
            }
        }
        SimpleAdminCommand command = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.END_OF_DAY.wireValue())
            .withInstrumentId(-1)
            .withParameter(date)
            .withCorrelationId(correlationId);
        return converter.toQueryResponseEntity(route(command, "rest@end-of-day"), "end-of-day");
    }

    // --- Kill switch endpoints ---

    /// Activates the kill switch for the given session.
    ///
    /// @param compId the session CompID to kill
    /// @return response indicating success or failure
    @PostMapping("/kill-switch/session/{compId}")
    public ResponseEntity<?> killSwitchSession(final @PathVariable String compId) {
        return routeSessionCommand(compId, AdminCommandType.KILL_SWITCH_SESSION, "kill-switch-session",
                "rest@kill-switch");
    }

    /// Activates the kill switch for the given firm.
    ///
    /// @param firmId the firm ID to kill
    /// @return response indicating success or failure
    @PostMapping("/kill-switch/firm/{firmId}")
    public ResponseEntity<?> killSwitchFirm(final @PathVariable int firmId) {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.KILL_SWITCH_FIRM.wireValue())
            .withFirmId(firmId)
            .withCorrelationId(correlationId);
        AdminResponse response = route(command, "rest@kill-switch");
        return converter.toResponseEntity(response, "kill-switch-firm", null);
    }

    /// Activates the kill switch for the given account.
    ///
    /// @param accountId the account ID to kill
    /// @return response indicating success or failure
    @PostMapping("/kill-switch/account/{accountId}")
    public ResponseEntity<?> killSwitchAccount(final @PathVariable int accountId) {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue())
            .withAccountId(accountId)
            .withCorrelationId(correlationId);
        AdminResponse response = route(command, "rest@kill-switch");
        return converter.toResponseEntity(response, "kill-switch-account", null);
    }

    /// Unblocks a previously killed session.
    ///
    /// @param compId the session CompID to unblock
    /// @return response indicating success or failure
    @PostMapping("/kill-switch/session/{compId}/unblock")
    public ResponseEntity<?> unblockSession(final @PathVariable String compId) {
        long correlationId = correlationIdGenerator.next();
        int sessionId = sessionResolver.sessionIdForCompId(compId);
        if (sessionId < 0) {
            return sessionNotFound(correlationId, compId, "unblock-session");
        }
        return routeUnblockCommand(correlationId, KillSwitchScope.SESSION,
                new SimpleAdminCommand().withSessionId(sessionId), "unblock-session");
    }

    /// Unblocks a previously killed firm.
    ///
    /// @param firmId the firm ID to unblock
    /// @return response indicating success or failure
    @PostMapping("/kill-switch/firm/{firmId}/unblock")
    public ResponseEntity<?> unblockFirm(final @PathVariable int firmId) {
        return routeUnblockCommand(correlationIdGenerator.next(), KillSwitchScope.FIRM,
                new SimpleAdminCommand().withFirmId(firmId), "unblock-firm");
    }

    /// Unblocks a previously killed account.
    ///
    /// @param accountId the account ID to unblock
    /// @return response indicating success or failure
    @PostMapping("/kill-switch/account/{accountId}/unblock")
    public ResponseEntity<?> unblockAccount(final @PathVariable int accountId) {
        return routeUnblockCommand(correlationIdGenerator.next(), KillSwitchScope.ACCOUNT,
                new SimpleAdminCommand().withAccountId(accountId), "unblock-account");
    }

    /// Queries the list of currently blocked targets.
    ///
    /// @return response containing blocked target information
    @GetMapping("/kill-switch/blocked")
    public ResponseEntity<?> queryBlocked() {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(
            AdminCommandType.QUERY_BLOCKED.wireValue(), -1, correlationId);
        AdminResponse response = route(command, "rest@query");
        return converter.toQueryResponseEntity(response, "query-blocked");
    }

    // --- Breach levels (T-0587, ADR 059) ---

    /// Releases every `operator` breach level of a firm's limit (`BREACH_RELEASE`, ADR 059 section
    /// 4). Served by the deciding gateway alone (gateway 1 on a matching cluster); any other answers
    /// 409 with a text that names it.
    ///
    /// @param firmId the firm
    /// @param limit the limit: `firm-open-exposure` or `firm-resting-orders`
    /// @return response indicating what was released, or why not
    @PostMapping("/breach-levels/firm/{firmId}/{limit}/release")
    public ResponseEntity<?> releaseBreachLevels(final @PathVariable int firmId, final @PathVariable String limit) {
        long correlationId = correlationIdGenerator.next();
        BreachLimit parsed = breachLimit(limit);
        if (parsed == null || firmId <= 0) {
            return converter.toResponseEntity(SimpleAdminResponse.badRequest(correlationId,
                    "firm " + firmId + ", limit '" + limit + "': the limit is firm-open-exposure or "
                            + "firm-resting-orders, the firm a positive id"), "breach-release", null);
        }
        SimpleAdminCommand command = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.BREACH_RELEASE.wireValue())
            .withInstrumentId(-1)
            .withFirmId(firmId)
            .withParameter(parsed.wireValue())
            .withCorrelationId(correlationId);
        return converter.toQueryResponseEntity(route(command, "rest@breach-release"), "breach-release");
    }

    /// A limit as the REST path names it: `firm-open-exposure` or `firm-resting-orders` (or its enum
    /// name).
    ///
    /// @param name the path's text
    /// @return the limit, or `null` if it names none
    static @Nullable BreachLimit breachLimit(final String name) {
        String normalised = name.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        for (final BreachLimit limit : BreachLimit.values()) {
            if (limit.name().equals(normalised)) {
                return limit;
            }
        }
        return null;
    }

    // --- Participant endpoints ---

    /// Suspends the given participant.
    ///
    /// @param compId the participant CompID
    /// @return response indicating success or failure
    @PostMapping("/participants/{compId}/suspend")
    public ResponseEntity<?> suspendParticipant(final @PathVariable String compId) {
        return routeSessionCommand(compId, AdminCommandType.SUSPEND_PARTICIPANT, "suspend-participant",
                "rest@participant");
    }

    /// Unsuspends the given participant.
    ///
    /// @param compId the participant CompID
    /// @return response indicating success or failure
    @PostMapping("/participants/{compId}/unsuspend")
    public ResponseEntity<?> unsuspendParticipant(final @PathVariable String compId) {
        return routeSessionCommand(compId, AdminCommandType.UNSUSPEND_PARTICIPANT, "unsuspend-participant",
                "rest@participant");
    }

    // --- Read-only query endpoints ---

    /// Queries the current trading state of the given instrument.
    ///
    /// @param symbol the instrument symbol
    /// @return response containing instrument state
    @GetMapping("/instruments/{symbol}/state")
    public ResponseEntity<?> queryInstrumentState(final @PathVariable String symbol) {
        long correlationId = correlationIdGenerator.next();
        int instrumentId;
        try {
            instrumentId = instrumentResolver.resolveSymbol(symbol);
        } catch (final InstrumentNotFoundException e) {
            return converter.toResponseEntity(
                SimpleAdminResponse.notFound(correlationId, e.getMessage()), "query-state", symbol);
        }
        SimpleAdminCommand command = new SimpleAdminCommand(
            AdminCommandType.QUERY_INSTRUMENT_STATE.wireValue(), instrumentId, correlationId);
        // T-0190: the body is the instrument's current trading state, as JSON.
        return converter.toQueryResponseEntity(route(command, "rest@query"), "query-state");
    }

    /// Queries the order book for the given instrument.
    ///
    /// @param symbol the instrument symbol
    /// @return response containing order book data
    @GetMapping("/instruments/{symbol}/book")
    public ResponseEntity<?> queryInstrumentBook(final @PathVariable String symbol) {
        return routeInstrumentCommand(symbol, AdminCommandType.QUERY_INSTRUMENT_BOOK, "query-book");
    }

    /// Queries the state of all instruments.
    ///
    /// @return response containing all instrument states
    @GetMapping("/instruments")
    public ResponseEntity<?> queryAllInstruments() {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(
            AdminCommandType.QUERY_ALL_INSTRUMENTS.wireValue(), -1, correlationId);
        AdminResponse response = route(command, "rest@query");
        return converter.toResponseEntity(response, "query-all-instruments", null);
    }

    /// Queries the state of all active sessions.
    ///
    /// @return response containing all session states
    @GetMapping("/sessions")
    public ResponseEntity<?> queryAllSessions() {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(
            AdminCommandType.QUERY_ALL_SESSIONS.wireValue(), -1, correlationId);
        AdminResponse response = route(command, "rest@query");
        return converter.toResponseEntity(response, "query-all-sessions", null);
    }

    /// Queries detailed state (open orders, rate-limit utilisation, OTR) for the participant's
    /// live session.
    ///
    /// T-0193: kept rather than retired. It is not shadowed by the typed membership route
    /// `GET /admin/sessions/{senderCompId}/{targetCompId}` (a different number of path segments),
    /// and it reports live runtime state that the typed configuration view does not.
    ///
    /// @param compId the participant CompID
    /// @return response containing session detail, or 404 if no session is bound for `compId`
    @GetMapping("/sessions/{compId}")
    public ResponseEntity<?> querySessionDetail(final @PathVariable String compId) {
        return routeSessionCommand(compId, AdminCommandType.QUERY_SESSION_DETAIL, "query-session-detail",
                "rest@query");
    }

    /// Queries the state of the given participant.
    ///
    /// @param compId the participant CompID
    /// @return response containing participant state
    @GetMapping("/participants/{compId}")
    public ResponseEntity<?> queryParticipant(final @PathVariable String compId) {
        return routeSessionCommand(compId, AdminCommandType.QUERY_PARTICIPANT, "query-participant",
                "rest@query");
    }

    /// Queries aggregate system health across all target processes.
    ///
    /// @return response containing health status for all targets
    @GetMapping("/health")
    public ResponseEntity<?> querySystemHealth() {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(
            AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue(), -1, correlationId);
        AdminResponse response = route(command, "rest@health");
        return converter.toResponseEntity(response, "query-health", null);
    }

    // --- Config update endpoint ---

    /// Updates a runtime configuration value. The command is sequenced through
    /// the matching layer so it is deterministic on recovery replay.
    ///
    /// @param key the configuration key (e.g. "risk.max-order-notional")
    /// @param value the new long value
    /// @return response indicating success or failure
    @PutMapping("/config/{key}")
    public ResponseEntity<?> updateConfig(
            final @PathVariable String key,
            final @RequestParam long value) {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.UPDATE_CONFIG.wireValue())
            .withConfigKey(key)
            .withParameter(value)
            .withCorrelationId(correlationId);
        AdminResponse response = route(command, "rest@config");
        return converter.toResponseEntity(response, "update-config", key);
    }

    // --- Helpers ---

    /// T-0192: routes `command` with the current request's principal and `reason` parameter attached.
    private AdminResponse route(final SimpleAdminCommand command, final String operatorId) {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servlet) {
            HttpServletRequest request = servlet.getRequest();
            Object principal = request.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE);
            command.withPrincipal(principal instanceof Principal known ? known
                            : new Principal("anonymous", Set.of(), "rest:unauthenticated"))
                    .withReason(request.getParameter("reason"));
        }
        return router.route(command, operatorId);
    }

    private ResponseEntity<?> routeInstrumentCommand(
            final String symbol, final AdminCommandType commandType, final String commandName) {
        long correlationId = correlationIdGenerator.next();
        int instrumentId = -1;
        try {
            instrumentId = instrumentResolver.resolveSymbol(symbol);
        } catch (final InstrumentNotFoundException e) {
            return converter.toResponseEntity(
                SimpleAdminResponse.notFound(correlationId, e.getMessage()),
                commandName, symbol);
        }
        SimpleAdminCommand command = new SimpleAdminCommand(commandType.wireValue(), instrumentId, correlationId);
        AdminResponse response = route(command, "rest@instrument");
        return converter.toResponseEntity(response, commandName, symbol);
    }

    /// T-0193: routes a command targeting one participant's live session, resolving the CompID in the
    /// path to the session id the session layer keys by.
    private ResponseEntity<?> routeSessionCommand(final String compId, final AdminCommandType commandType,
            final String commandName, final String operatorId) {
        long correlationId = correlationIdGenerator.next();
        int sessionId = sessionResolver.sessionIdForCompId(compId);
        if (sessionId < 0) {
            return sessionNotFound(correlationId, compId, commandName);
        }
        SimpleAdminCommand command = new SimpleAdminCommand()
            .withCommandType(commandType.wireValue())
            .withInstrumentId(-1)
            .withSessionId(sessionId)
            .withCorrelationId(correlationId);
        AdminResponse response = route(command, operatorId);
        return converter.toResponseEntity(response, commandName, null);
    }

    /// T-0193: `UNBLOCK_TARGET` carries its scope in `parameter` and the id in the scope's field.
    private ResponseEntity<?> routeUnblockCommand(final long correlationId, final KillSwitchScope scope,
            final SimpleAdminCommand target, final String commandName) {
        SimpleAdminCommand command = target
            .withCommandType(AdminCommandType.UNBLOCK_TARGET.wireValue())
            .withInstrumentId(-1)
            .withParameter(scope.wireValue())
            .withCorrelationId(correlationId);
        AdminResponse response = route(command, "rest@unblock");
        return converter.toResponseEntity(response, commandName, null);
    }

    private ResponseEntity<?> sessionNotFound(final long correlationId, final String compId,
            final String commandName) {
        return converter.toResponseEntity(
            SimpleAdminResponse.notFound(correlationId, "No live session for CompID " + compId),
            commandName, null);
    }
}
