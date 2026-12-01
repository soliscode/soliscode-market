/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;

/// Implements [com.soliscode.market.api.AdminCommandHandler] for the session process.
///
/// Handles admin commands directed to the session layer via `AdminTransport`. In Topology A,
/// wired as the target of an `InProcessAdminTransport`. In Topology B/C,
/// `AdminCommandListener` calls `.handle(AdminCommand)` on its dedicated thread.
///
/// Thread safety: `.handle` is called from the admin command listener thread. All reads of
/// normally session-thread-only state (e.g. `OrderContextStore`) use snapshot methods.
public final class SessionAdminCommandHandler implements com.soliscode.market.api.AdminCommandHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SessionAdminCommandHandler.class);

    /// Principal used when an admin FIX `SUSPEND_PARTICIPANT` command
    /// translates to a `MembershipService.suspendFirm(...)` call. The
    /// admin-FIX protocol doesn't carry a named principal today, so
    /// suspensions issued over FIX are attributed to the SYSTEM principal
    /// for audit. REST-issued suspensions carry their own principal
    /// through the admin REST controller (Phase 3b.2).
    private static final Principal ADMIN_FIX_PRINCIPAL = Principal.SYSTEM;

    private final MembershipService membershipService;
    private final SessionRegistry sessionRegistry;
    private final OrderContextStore orderContextStore;
    /// sessionId -> SessionRateLimitContext; maintained by the Artio acceptor.
    private final Map<Integer, SessionRateLimitContext> sessionRateLimitContexts;

    /// Creates a handler wired to the given session-layer
    /// registries.
    ///
    /// @param membershipServiceArg firm / account entity registry; used for
    ///        firm-level suspension (replaces the Phase-1 CompID-keyed
    ///        `ParticipantSuspensionRegistry`)
    /// @param sessionRegistryArg session metadata
    /// @param orderContextStoreArg order context store
    /// @param sessionRateLimitContextsArg per-session rate contexts
    public SessionAdminCommandHandler(
            final MembershipService membershipServiceArg,
            final SessionRegistry sessionRegistryArg,
            final OrderContextStore orderContextStoreArg,
            final Map<Integer, SessionRateLimitContext> sessionRateLimitContextsArg) {
        this.membershipService = membershipServiceArg;
        this.sessionRegistry = sessionRegistryArg;
        this.orderContextStore = orderContextStoreArg;
        this.sessionRateLimitContexts = sessionRateLimitContextsArg;
    }

    @Override
    public AdminResponse handle(final AdminCommand command) {
        int type = command.commandType();
        try {
            return dispatch(type, command);
        } catch (final Exception e) {
            LOG.error("SessionAdminCommandHandler error for type={}", type, e);
            return response(AdminResponseStatus.ERROR.wireValue(), command.correlationId(),
                    "Internal error: " + e.getMessage());
        }
    }

    // --- private dispatch ---

    private AdminResponse dispatch(final int type, final AdminCommand command) {
        if (type == AdminCommandType.SUSPEND_PARTICIPANT.wireValue()) {
            return handleSuspendParticipant(command);
        } else if (type == AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue()) {
            return handleUnsuspendParticipant(command);
        } else if (type == AdminCommandType.QUERY_ALL_SESSIONS.wireValue()) {
            return handleQueryAllSessions(command);
        } else if (type == AdminCommandType.QUERY_SESSION_DETAIL.wireValue()) {
            return handleQuerySessionDetail(command);
        } else if (type == AdminCommandType.QUERY_PARTICIPANT.wireValue()) {
            return handleQueryParticipant(command);
        } else if (type == AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue()) {
            return handleQuerySystemHealth(command);
        }
        return response(AdminResponseStatus.NOT_FOUND.wireValue(), command.correlationId(),
                "Command type " + type + " not handled");
    }

    private AdminResponse handleSuspendParticipant(final AdminCommand command) {
        int sessionId = command.sessionId();
        SessionRegistry.SessionInfo info = sessionRegistry.getBySessionId(sessionId);
        if (info == null) {
            return response(AdminResponseStatus.NOT_FOUND.wireValue(), command.correlationId(),
                    "Session " + sessionId + " not found");
        }
        // Phase 3b: suspension moves from the CompID-keyed
        // `ParticipantSuspensionRegistry` to firm-level via
        // `MembershipService.suspendFirm(firmId)`. If the session has
        // no firm (firmId=0), the admin command is a no-op and we
        // return NOT_FOUND so the operator sees the configuration issue.
        int firmId = info.firmId();
        if (firmId == 0) {
            return response(AdminResponseStatus.NOT_FOUND.wireValue(), command.correlationId(),
                    "Session " + sessionId + " has no firm mapping; cannot suspend");
        }
        return await(membershipService.suspendFirm(firmId, ADMIN_FIX_PRINCIPAL,
                "admin-fix SUSPEND_PARTICIPANT sessionId=" + sessionId),
                command.correlationId(),
                "Firm " + firmId + " suspended (sessionId=" + sessionId + ")");
    }

    private AdminResponse handleUnsuspendParticipant(final AdminCommand command) {
        int sessionId = command.sessionId();
        SessionRegistry.SessionInfo info = sessionRegistry.getBySessionId(sessionId);
        if (info == null) {
            return response(AdminResponseStatus.NOT_FOUND.wireValue(), command.correlationId(),
                    "Session " + sessionId + " not found");
        }
        int firmId = info.firmId();
        if (firmId == 0) {
            return response(AdminResponseStatus.NOT_FOUND.wireValue(), command.correlationId(),
                    "Session " + sessionId + " has no firm mapping; cannot resume");
        }
        return await(membershipService.resumeFirm(firmId, ADMIN_FIX_PRINCIPAL,
                "admin-fix UNSUSPEND_PARTICIPANT sessionId=" + sessionId),
                command.correlationId(),
                "Firm " + firmId + " resumed (sessionId=" + sessionId + ")");
    }

    private AdminResponse handleQueryAllSessions(final AdminCommand command) {
        long suspendedCount = membershipService.allFirms().stream()
                .filter(Firm::suspended)
                .count();
        StringBuilder json = new StringBuilder("{\"sessions\":[");
        // Simplified: real implementation iterates active sessions from MarketAcceptor
        json.append("],\"suspendedFirmCount\":").append(suspendedCount).append("}");
        return ok(command.correlationId(), json.toString());
    }

    private AdminResponse handleQuerySessionDetail(final AdminCommand command) {
        int sessionId = command.sessionId();
        // T-0182: the participant's own, by its CompID: another's saved order can have this number.
        SessionRegistry.SessionInfo info = sessionRegistry.getBySessionId(sessionId);
        int openOrders = orderContextStore.countNonTerminal(sessionId, info != null ? info.targetCompId() : null);
        SessionRateLimitContext rateLimitCtx = sessionRateLimitContexts.get(sessionId);
        double utilization = -1.0;
        double otrRatio = -1.0;
        if (rateLimitCtx != null) {
            // The bucket is never null (SessionRateLimitContext makes it); the monitor may be.
            utilization = rateLimitCtx.tokenBucket().utilizationPct();
            OrderToTradeMonitor otr = rateLimitCtx.otrMonitor();
            if (otr != null) {
                otrRatio = otr.currentRatio();
            }
        }
        String payload = "{\"sessionId\":" + sessionId
                + ",\"openOrders\":" + openOrders
                + ",\"rateLimitUtilizationPct\":" + String.format("%.2f", utilization)
                + ",\"otrRatio\":" + (Double.isInfinite(otrRatio) ? "\"Infinity\"" : String.format("%.4f", otrRatio))
                + "}";
        return ok(command.correlationId(), payload);
    }

    private AdminResponse handleQueryParticipant(final AdminCommand command) {
        int sessionId = command.sessionId();
        SessionRegistry.SessionInfo info = sessionRegistry.getBySessionId(sessionId);
        if (info == null) {
            return response(AdminResponseStatus.NOT_FOUND.wireValue(), command.correlationId(),
                    "Participant not found for sessionId=" + sessionId);
        }
        String participantCompId = info.targetCompId();
        int firmId = info.firmId();
        boolean suspended = firmId != 0
                && membershipService.findFirm(firmId).map(Firm::suspended).orElse(false);
        String payload = "{\"senderCompId\":\"" + participantCompId
                + "\",\"firmId\":" + firmId
                + ",\"sessionType\":\"" + info.sessionType()
                + "\",\"suspended\":" + suspended + "}";
        return ok(command.correlationId(), payload);
    }

    private AdminResponse handleQuerySystemHealth(final AdminCommand command) {
        long suspendedFirms = membershipService.allFirms().stream()
                .filter(Firm::suspended)
                .count();
        String payload = "{\"process\":\"session\",\"status\":\"UP\""
                + ",\"suspendedFirms\":" + suspendedFirms + "}";
        return ok(command.correlationId(), payload);
    }

    private AdminResponse await(final CompletableFuture<Void> future,
                                final long correlationId, final String successPayload) {
        try {
            future.get(5, TimeUnit.SECONDS);
            return ok(correlationId, successPayload);
        } catch (final TimeoutException te) {
            return response(AdminResponseStatus.ERROR.wireValue(), correlationId,
                    "Timed out waiting for membership mutation");
        } catch (final ExecutionException ee) {
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            return response(AdminResponseStatus.ERROR.wireValue(), correlationId,
                    cause.getMessage() != null ? cause.getMessage() : cause.toString());
        } catch (final InterruptedException ie) {
            Thread.currentThread().interrupt();
            return response(AdminResponseStatus.ERROR.wireValue(), correlationId,
                    "Interrupted waiting for membership mutation");
        }
    }

    // --- response builders ---

    private static AdminResponse ok(final long correlationId, final String payload) {
        return response(AdminResponseStatus.OK.wireValue(), correlationId, payload);
    }

    private static AdminResponse response(final int status, final long correlationId, final String payload) {
        return new AdminResponse() {
            @Override public int status()           { return status; }
            @Override public long correlationId()   { return correlationId; }
            @Override public long sequenceNumber()  { return 0L; }
            @Override public String payload()       { return payload; }
        };
    }
}
