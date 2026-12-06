/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.KillSwitchScope;

/// Handles session-layer admin commands from the admin transport.
///
/// Processes `BLOCK_TARGET`, `UNBLOCK_TARGET`, kill-switch commands, `BREACH_RELEASE` (T-0587), and forwards
/// session-specific queries to `SessionAdminCommandHandler`.
///
/// Thread safety: called from the admin command listener thread (single dedicated thread).
public final class AdminCommandHandler implements com.soliscode.market.api.AdminCommandHandler {

    private static final Logger LOG = LoggerFactory.getLogger(AdminCommandHandler.class);

    private final KillSwitchRegistry killSwitchRegistry;
    private final SessionAdminCommandHandler sessionAdminHandler;
    @SuppressWarnings("UnusedVariable") // wired for future participant lookup on admin commands
    private final SessionRegistry sessionRegistry;
    /// T-0587: where `BREACH_RELEASE` goes; the decider where this process decides breach levels.
    private volatile BreachReleases breachReleases = BreachReleases.NOT_DECIDER;

    /// Creates a handler wired to the kill-switch registry and session admin handler.
    ///
    /// @param killSwitchRegistryArg registry for session/firm/account kill switches
    /// @param sessionAdminHandlerArg delegate for session-specific admin queries
    /// @param sessionRegistryArg participant lookup for admin commands
    public AdminCommandHandler(
            final KillSwitchRegistry killSwitchRegistryArg,
            final SessionAdminCommandHandler sessionAdminHandlerArg,
            final SessionRegistry sessionRegistryArg) {
        this.killSwitchRegistry = killSwitchRegistryArg;
        this.sessionAdminHandler = sessionAdminHandlerArg;
        this.sessionRegistry = sessionRegistryArg;
    }

    /// T-0587 (ADR 059, section 4): sets where `BREACH_RELEASE` goes. Left unset, the process does not
    /// decide breach levels, and refuses it with a text that names the decider.
    ///
    /// @param releases the decider, or a refusal of this process's own
    public void setBreachReleases(final BreachReleases releases) {
        this.breachReleases = releases;
    }

    @Override
    public AdminResponse handle(final AdminCommand command) {
        int type = command.commandType();
        try {
            return dispatch(type, command);
        } catch (final Exception e) {
            LOG.error("Admin command handler error for type={}", type, e);
            return response(AdminResponseStatus.ERROR.wireValue(), command.correlationId(),
                            "Internal error: " + e.getMessage());
        }
    }

    // --- private dispatch ---

    private AdminResponse dispatch(final int type, final AdminCommand command) {
        if (type == AdminCommandType.KILL_SWITCH_SESSION.wireValue()) {
            return handleKillSwitchSession(command);
        } else if (type == AdminCommandType.KILL_SWITCH_FIRM.wireValue()) {
            return handleKillSwitchFirm(command);
        } else if (type == AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue()) {
            return handleKillSwitchAccount(command);
        } else if (type == AdminCommandType.BLOCK_TARGET.wireValue()) {
            return handleBlockTarget(command);
        } else if (type == AdminCommandType.UNBLOCK_TARGET.wireValue()) {
            return handleUnblockTarget(command);
        } else if (type == AdminCommandType.QUERY_BLOCKED.wireValue()) {
            return ok(command.correlationId(), blockedJson());
        } else if (type == AdminCommandType.BREACH_RELEASE.wireValue()) {
            return handleBreachRelease(command);
        } else if (type == AdminCommandType.SUSPEND_PARTICIPANT.wireValue()
                || type == AdminCommandType.UNSUSPEND_PARTICIPANT.wireValue()
                || type == AdminCommandType.QUERY_ALL_SESSIONS.wireValue()
                || type == AdminCommandType.QUERY_SESSION_DETAIL.wireValue()
                || type == AdminCommandType.QUERY_PARTICIPANT.wireValue()
                || type == AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue()) {
            return sessionAdminHandler.handle(command);
        } else {
            return response(AdminResponseStatus.NOT_FOUND.wireValue(), command.correlationId(),
                            "Command type " + type + " not handled by session layer");
        }
    }

    private AdminResponse handleKillSwitchSession(final AdminCommand command) {
        int sessionId = command.sessionId();
        killSwitchRegistry.blockSession(sessionId);
        LOG.warn("KILL_SWITCH_SESSION activated: sessionId={}", sessionId);
        return ok(command.correlationId(), "Kill switch activated for session " + sessionId);
    }

    private AdminResponse handleKillSwitchFirm(final AdminCommand command) {
        int firmId = command.firmId();
        killSwitchRegistry.blockFirm(firmId);
        LOG.warn("KILL_SWITCH_FIRM activated: firmId={}", firmId);
        return ok(command.correlationId(), "Kill switch activated for firm " + firmId);
    }

    private AdminResponse handleKillSwitchAccount(final AdminCommand command) {
        int accountId = command.accountId();
        killSwitchRegistry.blockAccount(accountId);
        LOG.warn("KILL_SWITCH_ACCOUNT activated: accountId={}", accountId);
        return ok(command.correlationId(), "Kill switch activated for account " + accountId);
    }

    private AdminResponse handleBlockTarget(final AdminCommand command) {
        return applyBlock(command, true);
    }

    private AdminResponse handleUnblockTarget(final AdminCommand command) {
        return applyBlock(command, false);
    }

    /// T-0193: blocks or unblocks exactly the target the command names — the scope in
    /// `parameter()` selects the registry and the matching id field. A command without a
    /// recognised scope is rejected rather than falling back to session 0.
    private AdminResponse applyBlock(final AdminCommand command, final boolean block) {
        KillSwitchScope scope = KillSwitchScope.fromWireValue(command.parameter());
        if (scope == null) {
            return response(AdminResponseStatus.ERROR.wireValue(), command.correlationId(),
                            "Missing or unknown kill-switch scope: " + command.parameter());
        }
        int id = scope.targetId(command);
        switch (scope) {
            case SESSION -> {
                if (block) {
                    killSwitchRegistry.blockSession(id);
                } else {
                    killSwitchRegistry.unblockSession(id);
                }
            }
            case FIRM -> {
                if (block) {
                    killSwitchRegistry.blockFirm(id);
                } else {
                    killSwitchRegistry.unblockFirm(id);
                }
            }
            case ACCOUNT -> {
                if (block) {
                    killSwitchRegistry.blockAccount(id);
                } else {
                    killSwitchRegistry.unblockAccount(id);
                }
            }
        }
        String verb = block ? "blocked" : "unblocked";
        LOG.warn("Kill-switch {} {} {}", scope, id, verb);
        return ok(command.correlationId(), scope + " " + id + " " + verb);
    }

    /// T-0587 (ADR 059, section 4): `BREACH_RELEASE` of the firm in `firmId` and the limit in
    /// `parameter`, served by the decider alone. Its answer is
    /// `{"firmId":…,"limit":"…","detail":"…"}`.
    private AdminResponse handleBreachRelease(final AdminCommand command) {
        BreachLimit limit = BreachLimit.fromWireValue(command.parameter());
        if (limit == null || command.firmId() <= 0) {
            return response(AdminResponseStatus.BAD_REQUEST.wireValue(), command.correlationId(),
                    "BREACH_RELEASE needs a firm and a limit (1 firm open exposure, 2 firm resting orders): firm "
                            + command.firmId() + ", limit " + command.parameter());
        }
        BreachReleases.Outcome outcome = breachReleases.release(command.firmId(), limit);
        if (!outcome.served()) {
            LOG.warn("BREACH_RELEASE of firm {} {} refused: {}", command.firmId(), limit, outcome.text());
            int status = outcome.queued() ? AdminResponseStatus.UNAVAILABLE.wireValue()
                    : AdminResponseStatus.INVALID_STATE.wireValue();
            return response(status, command.correlationId(), outcome.text());
        }
        LOG.warn("BREACH_RELEASE of firm {} {}: {}", command.firmId(), limit, outcome.text());
        String body = "{\"firmId\":" + command.firmId() + ",\"limit\":\"" + limit
                + "\",\"detail\":\"" + outcome.text().replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
        return outcome.queued() ? response(AdminResponseStatus.ACCEPTED.wireValue(), command.correlationId(), body)
                : ok(command.correlationId(), body);
    }

    /// T-0190: `QUERY_BLOCKED` — the current kill-switch blocks, as
    /// `{"sessions":[..],"firms":[..],"accounts":[..]}` (ids ascending).
    private String blockedJson() {
        return "{\"sessions\":" + killSwitchRegistry.blockedSessions()
                + ",\"firms\":" + killSwitchRegistry.blockedFirms()
                + ",\"accounts\":" + killSwitchRegistry.blockedAccounts() + "}";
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
