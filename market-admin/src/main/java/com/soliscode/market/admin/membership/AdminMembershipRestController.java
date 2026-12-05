/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.membership;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import jakarta.servlet.http.HttpServletRequest;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soliscode.market.admin.AdminApiKeyFilter;
import com.soliscode.market.api.Account;
import com.soliscode.market.api.AccountUpdate;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.FirmUpdate;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.SessionUpdate;

import tools.jackson.databind.JsonNode;

/// REST endpoints for `MembershipService` firm + account CRUD. Feature 031 Phase 3b.2.
///
/// Endpoints:
/// - `POST   /admin/firms`                  — create firm
/// - `PATCH  /admin/firms/{id}`             — partial update
/// - `POST   /admin/firms/{id}/suspend`     — suspend firm
/// - `POST   /admin/firms/{id}/resume`      — resume firm
/// - `POST   /admin/accounts`               — create account
/// - `PATCH  /admin/accounts/{id}`          — partial update
/// - `DELETE /admin/accounts/{id}`          — close account
///
/// Authorization is enforced inside `MembershipService` (firm-admin vs.
/// risk-admin vs. venue-operator). This controller only wires JSON parsing,
/// principal extraction (via `AdminApiKeyFilter.REQUEST_ATTRIBUTE`), and HTTP
/// response mapping. Every mutation requires a non-blank `reason` field
/// (audit discipline — matches the Phase 2 admin-config controller).
///
/// Response codes:
/// - 200 OK — applied
/// - 400 BAD_REQUEST — malformed body, missing reason, validation failure
/// - 403 FORBIDDEN — principal lacks the required role
/// - 404 NOT_FOUND — unknown firm/account id
/// - 409 CONFLICT — duplicate id / name collision
/// - 504 GATEWAY_TIMEOUT — broadcast publish did not complete
@RestController
@RequestMapping("/admin")
public class AdminMembershipRestController {

    private static final Logger LOG = LoggerFactory.getLogger(
            AdminMembershipRestController.class);

    private static final long DEFAULT_TIMEOUT_MS = 5_000L;

    private final MembershipService membershipService;
    private final long timeoutMs;

    /// Creates the controller with default timeout.
    ///
    /// @param membershipServiceArg the firm/account entity service
    public AdminMembershipRestController(final MembershipService membershipServiceArg) {
        this(membershipServiceArg, DEFAULT_TIMEOUT_MS);
    }

    /// Creates the controller with an overridden timeout (tests).
    ///
    /// @param membershipServiceArg the service
    /// @param timeoutMsArg         completion timeout for each mutation
    public AdminMembershipRestController(final MembershipService membershipServiceArg,
                                         final long timeoutMsArg) {
        this.membershipService = membershipServiceArg;
        this.timeoutMs = timeoutMsArg;
    }

    // ------------------------------------------------------------------
    // Firm GET endpoints
    // ------------------------------------------------------------------

    /// Returns all firms (active and suspended).
    ///
    /// @return 200 with `{"firms": [...]}`
    @GetMapping(value = "/firms", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listFirms() {
        return ResponseEntity.ok(Map.of("firms", membershipService.allFirms()));
    }

    /// Returns a single firm by id.
    ///
    /// @param id firm id
    /// @return 200 with the firm, or 404 if unknown
    @GetMapping(value = "/firms/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getFirm(final @PathVariable("id") int id) {
        return membershipService.findFirm(id)
                .<ResponseEntity<?>>map(firm -> ResponseEntity.ok(Map.of("firm", firm)))
                .orElseGet(() -> ResponseEntity.status(404).body(
                        Map.of("code", "NOT_FOUND", "reason", "unknown firm " + id)));
    }

    /// Returns all accounts (active and closed).
    ///
    /// @return 200 with `{"accounts": [...]}`
    @GetMapping(value = "/accounts", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listAccounts() {
        return ResponseEntity.ok(Map.of("accounts", membershipService.allAccounts()));
    }

    /// Returns a single account by id.
    ///
    /// @param id account id
    /// @return 200 with the account, or 404 if unknown
    @GetMapping(value = "/accounts/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getAccount(final @PathVariable("id") int id) {
        return membershipService.findAccount(id)
                .<ResponseEntity<?>>map(account -> ResponseEntity.ok(Map.of("account", account)))
                .orElseGet(() -> ResponseEntity.status(404).body(
                        Map.of("code", "NOT_FOUND", "reason", "unknown account " + id)));
    }

    /// Returns all sessions (active and soft-removed).
    ///
    /// @return 200 with `{"sessions": [...]}`
    @GetMapping(value = "/sessions", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> listSessions() {
        return ResponseEntity.ok(Map.of("sessions", membershipService.allSessions()));
    }

    /// Returns a single session by `(senderCompId, targetCompId)` pair.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the client CompID
    /// @return 200 with the session, or 404 if unknown
    @GetMapping(value = "/sessions/{senderCompId}/{targetCompId}",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getSession(
            final @PathVariable("senderCompId") String senderCompId,
            final @PathVariable("targetCompId") String targetCompId) {
        return membershipService.findSession(senderCompId, targetCompId)
                .<ResponseEntity<?>>map(s -> ResponseEntity.ok(Map.of("session", s)))
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of(
                        "code", "NOT_FOUND",
                        "reason", "unknown session " + senderCompId + "/" + targetCompId)));
    }

    // ------------------------------------------------------------------
    // Firm mutation endpoints
    // ------------------------------------------------------------------

    /// Create a firm. Body: `{"id": int, "name": string, "smpEnabled": bool, "reason": string}`.
    ///
    /// @param body    JSON body
    /// @param request HTTP request (for principal)
    /// @return structured response
    @PostMapping(value = "/firms", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createFirm(final @RequestBody JsonNode body,
                                        final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        if (body == null) {
            return badRequest("MISSING_BODY", "request body is required");
        }
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON",
                    "reason is mandatory for membership mutations");
        }
        Integer id = body.hasNonNull("id") ? body.get("id").asInt() : null;
        String name = body.hasNonNull("name") ? body.get("name").asString() : null;
        boolean smpEnabled = body.hasNonNull("smpEnabled") && body.get("smpEnabled").asBoolean();
        if (id == null || name == null) {
            return badRequest("MISSING_FIELD",
                    "id and name are required");
        }
        NewFirmRequest req;
        try {
            req = new NewFirmRequest(id, name, smpEnabled);
        } catch (final IllegalArgumentException e) {
            return badRequest("INVALID", String.valueOf(e.getMessage()));
        }
        CompletableFuture<Firm> future =
                membershipService.createFirm(req, principal, reason);
        return awaitEntity(future, "firm " + id);
    }

    /// Partial-update a firm. Body: `{"name"?: string, "smpEnabled"?: bool, "reason": string}`.
    ///
    /// @param id      firm id
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PatchMapping(value = "/firms/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateFirm(final @PathVariable("id") int id,
                                        final @RequestBody JsonNode body,
                                        final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON",
                    "reason is mandatory for membership mutations");
        }
        String name = body != null && body.hasNonNull("name")
                ? body.get("name").asString() : null;
        Boolean smpEnabled = (body != null && body.hasNonNull("smpEnabled"))
                ? body.get("smpEnabled").asBoolean() : null;
        FirmUpdate update = new FirmUpdate(name, smpEnabled);
        if (update.isEmpty()) {
            return badRequest("EMPTY_UPDATE",
                    "update body must include at least one field to change");
        }
        CompletableFuture<Firm> future =
                membershipService.updateFirm(id, update, principal, reason);
        return awaitEntity(future, "firm " + id);
    }

    /// Suspend a firm. Body: `{"reason": string}`.
    ///
    /// @param id      firm id
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PostMapping(value = "/firms/{id}/suspend", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> suspendFirm(final @PathVariable("id") int id,
                                         final @RequestBody JsonNode body,
                                         final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON",
                    "reason is mandatory for membership mutations");
        }
        return awaitVoid(membershipService.suspendFirm(id, principal, reason),
                "firm " + id + " suspended");
    }

    /// Resume a firm. Body: `{"reason": string}`.
    ///
    /// @param id      firm id
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PostMapping(value = "/firms/{id}/resume", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> resumeFirm(final @PathVariable("id") int id,
                                        final @RequestBody JsonNode body,
                                        final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON",
                    "reason is mandatory for membership mutations");
        }
        return awaitVoid(membershipService.resumeFirm(id, principal, reason),
                "firm " + id + " resumed");
    }

    // ------------------------------------------------------------------
    // Account endpoints
    // ------------------------------------------------------------------

    /// Create an account.
    ///
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PostMapping(value = "/accounts", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> createAccount(final @RequestBody JsonNode body,
                                           final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        if (body == null) {
            return badRequest("MISSING_BODY", "request body is required");
        }
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON",
                    "reason is mandatory for membership mutations");
        }
        Integer id      = body.hasNonNull("id")      ? body.get("id").asInt()      : null;
        Integer firmId  = body.hasNonNull("firmId")  ? body.get("firmId").asInt()  : null;
        String  name    = body.hasNonNull("name")    ? body.get("name").asString()   : null;
        if (id == null || firmId == null || name == null) {
            return badRequest("MISSING_FIELD",
                    "id, firmId, and name are required");
        }
        long maxOrderNotional    = readLong(body, "maxOrderNotional");
        long maxOpenExposure     = readLong(body, "maxOpenExposure");
        long maxNetLongPosition  = readLong(body, "maxNetLongPosition");
        long maxNetShortPosition = readLong(body, "maxNetShortPosition");
        long maxGrossPosition    = readLong(body, "maxGrossPosition");
        long maxDailyQty         = readLong(body, "maxDailyQty");
        long maxDailyNotional    = readLong(body, "maxDailyNotional");
        NewAccountRequest req;
        try {
            req = new NewAccountRequest(id, firmId, name,
                    maxOrderNotional, maxOpenExposure,
                    maxNetLongPosition, maxNetShortPosition, maxGrossPosition,
                    maxDailyQty, maxDailyNotional);
        } catch (final IllegalArgumentException e) {
            return badRequest("INVALID", String.valueOf(e.getMessage()));
        }
        CompletableFuture<Account> future =
                membershipService.createAccount(req, principal, reason);
        return awaitEntity(future, "account " + id);
    }

    /// Partial-update an account. Risk-field changes require `RISK_ADMIN`.
    ///
    /// @param id      account id
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PatchMapping(value = "/accounts/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateAccount(final @PathVariable("id") int id,
                                           final @RequestBody JsonNode body,
                                           final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON",
                    "reason is mandatory for membership mutations");
        }
        String name              = optString(body, "name");
        Long maxOrderNotional    = optLong(body,   "maxOrderNotional");
        Long maxOpenExposure     = optLong(body,   "maxOpenExposure");
        Long maxNetLongPosition  = optLong(body,   "maxNetLongPosition");
        Long maxNetShortPosition = optLong(body,   "maxNetShortPosition");
        Long maxGrossPosition    = optLong(body,   "maxGrossPosition");
        Long maxDailyQty         = optLong(body,   "maxDailyQty");
        Long maxDailyNotional    = optLong(body,   "maxDailyNotional");
        AccountUpdate update = new AccountUpdate(
                name, maxOrderNotional, maxOpenExposure,
                maxNetLongPosition, maxNetShortPosition, maxGrossPosition,
                maxDailyQty, maxDailyNotional);
        if (update.isEmpty()) {
            return badRequest("EMPTY_UPDATE",
                    "update body must include at least one field to change");
        }
        CompletableFuture<Account> future =
                membershipService.updateAccount(id, update, principal, reason);
        return awaitEntity(future, "account " + id);
    }

    /// Close an account.
    ///
    /// @param id      account id
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @DeleteMapping(value = "/accounts/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> closeAccount(final @PathVariable("id") int id,
                                          final @RequestBody JsonNode body,
                                          final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON",
                    "reason is mandatory for membership mutations");
        }
        return awaitVoid(membershipService.closeAccount(id, principal, reason),
                "account " + id + " closed");
    }

    // ------------------------------------------------------------------
    // Session endpoints (Feature 031 Phase 4.2)
    // ------------------------------------------------------------------
    //
    // Sessions are identified by the `(senderCompId, targetCompId)` pair —
    // the same client CompID can legitimately connect to different acceptors
    // (e.g. order-entry + drop-copy) with separate session records. URL
    // paths carry both IDs as path segments. `MembershipAcceptorSessionProvider`
    // + QFJ `DynamicAcceptorSessionProvider` accept logons for runtime-added
    // sessions without restart.

    /// Add a session to a firm. Body:
    /// ```
    /// {"targetCompId": "CLIENT1", "senderCompId": "MARKET",
    ///  "sessionType": "ORDER_ENTRY", "cancelOnDisconnect": true,
    ///  "rfqRole": "BOTH", "reason": "new client onboarding"}
    /// ```
    /// `rfqRole` (T-0301) is `REQUESTER`, `DEALER` or `BOTH` (the default).
    /// ```
    /// ```
    ///
    /// @param firmId  firm id from the URL
    /// @param body    JSON body
    /// @param request HTTP request
    /// @return structured response
    @PostMapping(value = "/firms/{firmId}/sessions",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> addSession(final @PathVariable("firmId") int firmId,
                                        final @RequestBody JsonNode body,
                                        final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        if (body == null) {
            return badRequest("MISSING_BODY", "request body is required");
        }
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON",
                    "reason is mandatory for membership mutations");
        }
        NewSessionRequest req;
        try {
            req = newSessionRequest(firmId, body);
        } catch (final Refusal refusal) {
            return badRequest(refusal.code, refusal.reason);
        }
        CompletableFuture<Session> future =
                membershipService.addSession(req, principal, reason);
        return awaitEntity(future, "session " + req.senderCompId() + "/" + req.targetCompId());
    }

    /// Reads an add-session body into a request, refusing the first field that is missing or invalid.
    private static NewSessionRequest newSessionRequest(final int firmId, final JsonNode body) {
        String targetCompId = requiredCompId(body, "targetCompId");
        String senderCompId = requiredCompId(body, "senderCompId");
        String sessionTypeStr = optString(body, "sessionType");
        SessionType sessionType;
        try {
            sessionType = SessionType.valueOf(
                    sessionTypeStr != null ? sessionTypeStr : "ORDER_ENTRY");
        } catch (final IllegalArgumentException ex) {
            throw new Refusal("INVALID", "unknown sessionType: " + sessionTypeStr);
        }
        boolean cancelOnDisconnect = Boolean.TRUE.equals(optBoolean(body, "cancelOnDisconnect"));
        String rfqRoleStr = optString(body, "rfqRole");
        RfqRole rfqRole = rfqRoleStr != null ? rfqRole(rfqRoleStr) : RfqRole.BOTH;
        // T-0303: whether the session's RFQ quotes are withdrawn when it disconnects (default true).
        boolean rfqCancelOnDisconnect = !Boolean.FALSE.equals(optBoolean(body, "rfqCancelOnDisconnect"));
        int gateway = gateway(body);
        try {
            return new NewSessionRequest(targetCompId, senderCompId, firmId,
                    sessionType, Set.of(), cancelOnDisconnect, rfqRole, rfqCancelOnDisconnect, gateway);
        } catch (final IllegalArgumentException ex) {
            throw new Refusal("INVALID", String.valueOf(ex.getMessage()));
        }
    }

    /// T-0522 (ADR 057, section 5): the gateway that serves the new session, 1 when absent; anything
    /// but a positive integer is refused. Whether the venue has it is the membership service's check.
    private static int gateway(final JsonNode body) {
        if (!body.hasNonNull("gateway")) {
            return 1;
        }
        JsonNode value = body.get("gateway");
        if (!value.isIntegralNumber() || value.asLong() < 1 || value.asLong() > Integer.MAX_VALUE) {
            throw new Refusal("INVALID", "gateway must be a positive integer");
        }
        return value.asInt();
    }

    /// A CompID field, refused when absent, null or blank.
    private static String requiredCompId(final JsonNode body, final String field) {
        String compId = optString(body, field);
        if (compId == null || compId.isBlank()) {
            throw new Refusal("MISSING_FIELD", field + " is required");
        }
        return compId;
    }

    /// T-0301: an RFQ role by name, refused when it names none.
    private static RfqRole rfqRole(final String name) {
        try {
            return RfqRole.valueOf(name);
        } catch (final IllegalArgumentException ex) {
            throw new Refusal("INVALID", "unknown rfqRole: " + name + " (REQUESTER, DEALER or BOTH)");
        }
    }

    private static @Nullable Boolean optBoolean(final @Nullable JsonNode body, final String field) {
        return (body != null && body.hasNonNull(field)) ? body.get(field).asBoolean() : null;
    }

    /// A request refused with a 400: its code and reason, thrown at the first field refused.
    private static final class Refusal extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String code;
        private final String reason;

        Refusal(final String codeArg, final String reasonArg) {
            super(reasonArg, null, false, false);
            this.code = codeArg;
            this.reason = reasonArg;
        }
    }

    /// Partial-update a session.
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the client CompID
    /// @param body         JSON body
    /// @param request      HTTP request
    /// @return structured response
    @PatchMapping(value = "/sessions/{senderCompId}/{targetCompId}",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> updateSession(
            final @PathVariable("senderCompId") String senderCompId,
            final @PathVariable("targetCompId") String targetCompId,
            final @RequestBody JsonNode body,
            final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON",
                    "reason is mandatory for membership mutations");
        }
        Boolean cancelOnDisconnect = optBoolean(body, "cancelOnDisconnect");
        // T-0301: the session's RFQ role.
        String rfqRoleStr = optString(body, "rfqRole");
        RfqRole rfqRole;
        try {
            rfqRole = rfqRoleStr != null ? rfqRole(rfqRoleStr) : null;
        } catch (final Refusal refusal) {
            return badRequest(refusal.code, refusal.reason);
        }
        Boolean rfqCancelOnDisconnect = optBoolean(body, "rfqCancelOnDisconnect");
        SessionUpdate update = new SessionUpdate(null, cancelOnDisconnect, rfqRole, rfqCancelOnDisconnect);
        if (update.isEmpty()) {
            return badRequest("EMPTY_UPDATE",
                    "update body must include at least one field to change");
        }
        CompletableFuture<Session> future = membershipService.updateSession(
                senderCompId, targetCompId, update, principal, reason);
        return awaitEntity(future, "session " + senderCompId + "/" + targetCompId);
    }

    /// Remove a session (soft delete).
    ///
    /// @param senderCompId the acceptor (server) CompID
    /// @param targetCompId the client CompID
    /// @param body         JSON body
    /// @param request      HTTP request
    /// @return structured response
    @DeleteMapping(value = "/sessions/{senderCompId}/{targetCompId}",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> removeSession(
            final @PathVariable("senderCompId") String senderCompId,
            final @PathVariable("targetCompId") String targetCompId,
            final @RequestBody JsonNode body,
            final HttpServletRequest request) {
        Principal principal = resolvePrincipal(request);
        String reason = extractReason(body);
        if (reason == null) {
            return badRequest("MISSING_REASON",
                    "reason is mandatory for membership mutations");
        }
        return awaitVoid(
                membershipService.removeSession(senderCompId, targetCompId, principal, reason),
                "session " + senderCompId + "/" + targetCompId + " removed");
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static Principal resolvePrincipal(final HttpServletRequest request) {
        Object attr = request.getAttribute(AdminApiKeyFilter.REQUEST_ATTRIBUTE);
        if (attr instanceof Principal p) {
            return p;
        }
        return new Principal("anonymous", Set.of(), "rest:unauthenticated");
    }

    private static @Nullable String extractReason(final @Nullable JsonNode body) {
        if (body == null || !body.hasNonNull("reason")) {
            return null;
        }
        String reason = body.get("reason").asString();
        return reason.isBlank() ? null : reason;
    }

    private static @Nullable String optString(final @Nullable JsonNode body, final String field) {
        return body != null && body.hasNonNull(field) ? body.get(field).asString() : null;
    }

    private static @Nullable Long optLong(final @Nullable JsonNode body, final String field) {
        return body != null && body.hasNonNull(field) ? body.get(field).asLong() : null;
    }

    private static long readLong(final JsonNode body, final String field) {
        return body.hasNonNull(field) ? body.get(field).asLong() : 0L;
    }

    private static ResponseEntity<?> badRequest(final String code, final String reason) {
        return ResponseEntity.badRequest().body(Map.of("code", code, "reason", reason));
    }

    private <T> ResponseEntity<?> awaitEntity(final CompletableFuture<T> future, final String label) {
        try {
            T entity = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return ResponseEntity.ok(Map.of("code", "OK", "entity", entity));
        } catch (final ExecutionException ex) {
            return translateFailure(ex.getCause(), label);
        } catch (final TimeoutException te) {
            LOG.warn("admin.membership.timeout label={}", label);
            return ResponseEntity.status(504).body(Map.of(
                    "code", "TIMEOUT",
                    "reason", "mutation did not complete within " + timeoutMs + "ms"));
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
            return ResponseEntity.status(503).body(Map.of(
                    "code", "INTERRUPTED",
                    "reason", "request interrupted"));
        }
    }

    private ResponseEntity<?> awaitVoid(final CompletableFuture<Void> future, final String message) {
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return ResponseEntity.ok(Map.of("code", "OK", "message", message));
        } catch (final ExecutionException ex) {
            return translateFailure(ex.getCause(), message);
        } catch (final TimeoutException te) {
            LOG.warn("admin.membership.timeout message={}", message);
            return ResponseEntity.status(504).body(Map.of(
                    "code", "TIMEOUT",
                    "reason", "mutation did not complete within " + timeoutMs + "ms"));
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
            return ResponseEntity.status(503).body(Map.of(
                    "code", "INTERRUPTED",
                    "reason", "request interrupted"));
        }
    }

    private static Optional<ResponseEntity<?>> classifyIllegalArgument(final IllegalArgumentException ex) {
        String message = ex.getMessage() != null ? ex.getMessage() : "bad request";
        if (message.startsWith("unknown firm") || message.startsWith("unknown account")) {
            return Optional.of(ResponseEntity.status(404).body(
                    Map.of("code", "NOT_FOUND", "reason", message)));
        }
        return Optional.empty();
    }

    private ResponseEntity<?> translateFailure(final @Nullable Throwable cause, final String label) {
        if (cause instanceof IllegalStateException ise) {
            String message = ise.getMessage() != null ? ise.getMessage() : "forbidden";
            if (message.contains("lacks required role")) {
                return ResponseEntity.status(403).body(
                        Map.of("code", "FORBIDDEN", "reason", message));
            }
            return ResponseEntity.status(409).body(
                    Map.of("code", "CONFLICT", "reason", message));
        }
        if (cause instanceof IllegalArgumentException iae) {
            return classifyIllegalArgument(iae).orElseGet(() ->
                    ResponseEntity.badRequest().body(
                            Map.of("code", "INVALID", "reason",
                                    iae.getMessage() != null ? iae.getMessage() : "invalid request")));
        }
        LOG.error("admin.membership.mutation-failed label={}", label, cause);
        return ResponseEntity.status(500).body(Map.of(
                "code", "INTERNAL",
                "reason", cause != null ? cause.getMessage() : "unknown error"));
    }
}
