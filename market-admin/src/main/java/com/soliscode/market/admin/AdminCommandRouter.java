/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.transport.admin.AdminTimeoutException;
import com.soliscode.market.transport.admin.AdminTransport;

/// Routes each AdminCommand to the correct AdminTransport target based on AdminCommandType.
///
/// Fans out QUERY_SYSTEM_HEALTH to all targets in parallel via AdminHealthAggregator.
/// Implements the two-step kill switch protocol: BLOCK_TARGET → session (separate
/// correlationId + audit), then KILL_SWITCH → sequencer.
///
/// Thread safety: shared-read — the routing table is immutable after construction;
/// send() is delegated to thread-safe AdminTransport implementations.
public class AdminCommandRouter {

    private static final Logger LOG = LoggerFactory.getLogger(AdminCommandRouter.class);

    /// Immutable after construction — no synchronisation needed during routing
    private final AdminTransport sequencerTransport;   // for command types 1–9
    private final AdminTransport sessionTransport;     // for command types 10–14, 23–25
    private final AdminTransport matchingTransport;    // for command types 20–22
    @SuppressWarnings({"Unusedvariable", "unused"}) // wired for QUERY_SYSTEM_HEALTH fan-out via healthAggregator
    private final AdminTransport marketDataTransport;  // for QUERY_SYSTEM_HEALTH fan-out
    private final AdminCommandLogger logger;
    private final AdminHealthAggregator healthAggregator;
    private final AdminCorrelationIdGenerator correlationIdGenerator;
    private final AdminAuditSink auditSink;
    private volatile @Nullable AdminTransport endOfDayTransport;

    /// Creates the command router with the given transports and collaborators.
    ///
    /// @param sequencerTransportArg transport for sequencer commands
    /// @param sessionTransportArg transport for session-layer commands
    /// @param matchingTransportArg transport for matching-engine queries
    /// @param marketDataTransportArg transport for market data queries
    /// @param loggerArg logs every command and response
    /// @param healthAggregatorArg fans out health queries to all targets
    /// @param correlationIdGeneratorArg generates correlation IDs for internal commands
    public AdminCommandRouter(
            final AdminTransport sequencerTransportArg,
            final AdminTransport sessionTransportArg,
            final AdminTransport matchingTransportArg,
            final AdminTransport marketDataTransportArg,
            final AdminCommandLogger loggerArg,
            final AdminHealthAggregator healthAggregatorArg,
            final AdminCorrelationIdGenerator correlationIdGeneratorArg) {
        this(sequencerTransportArg, sessionTransportArg, matchingTransportArg, marketDataTransportArg, loggerArg,
                healthAggregatorArg, correlationIdGeneratorArg, AdminAuditSink.NONE);
    }

    /// Creates the command router with an audit sink for state-changing commands (T-0192).
    ///
    /// @param sequencerTransportArg transport for sequencer commands
    /// @param sessionTransportArg transport for session-layer commands
    /// @param matchingTransportArg transport for matching-engine queries
    /// @param marketDataTransportArg transport for market data queries
    /// @param loggerArg logs every command and response
    /// @param healthAggregatorArg fans out health queries to all targets
    /// @param correlationIdGeneratorArg generates correlation IDs for internal commands
    /// @param auditSinkArg records every routed state-changing command with its outcome
    public AdminCommandRouter(
            final AdminTransport sequencerTransportArg,
            final AdminTransport sessionTransportArg,
            final AdminTransport matchingTransportArg,
            final AdminTransport marketDataTransportArg,
            final AdminCommandLogger loggerArg,
            final AdminHealthAggregator healthAggregatorArg,
            final AdminCorrelationIdGenerator correlationIdGeneratorArg,
            final AdminAuditSink auditSinkArg) {
        this.sequencerTransport = sequencerTransportArg;
        this.sessionTransport = sessionTransportArg;
        this.matchingTransport = matchingTransportArg;
        this.marketDataTransport = marketDataTransportArg;
        this.logger = loggerArg;
        this.healthAggregator = healthAggregatorArg;
        this.correlationIdGenerator = correlationIdGeneratorArg;
        this.auditSink = auditSinkArg;
    }

    /// Routes the command to the appropriate target and returns the response.
    /// Logs the command and response via AdminCommandLogger.
    ///
    /// @param command the command to route; must not be null
    /// @param operatorId FIX CompID or REST source address (for audit logging)
    ///
    /// @return the response from the target process
    public AdminResponse route(final AdminCommand command, final String operatorId) {
        long startNanos = System.nanoTime();
        AdminResponse response = doRoute(command);
        logger.log(command, response, operatorId, startNanos);
        if (isMutation(command.commandType())) {
            try {
                auditSink.record(command, response);
            } catch (final RuntimeException e) {
                LOG.error("Admin audit record failed: commandType={} correlationId={}", command.commandType(),
                        command.correlationId(), e);
            }
        }
        return response;
    }

    /// T-0192: a state-changing command type, audited on every route (whatever its outcome).
    private static boolean isMutation(final int commandType) {
        for (final AdminCommandType type : AdminCommandType.values()) {
            if (type.wireValue() == commandType) {
                return type.isStateMutating();
            }
        }
        return false;
    }

    private AdminResponse doRoute(final AdminCommand command) {
        int commandType = command.commandType();

        // QUERY_SYSTEM_HEALTH — fan out to all targets
        if (commandType == AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue()) {
            return healthAggregator.queryHealth(command.correlationId());
        }

        // Kill switch two-step protocol:
        // Step 1: BLOCK_TARGET to session layer (separate correlationId)
        // Step 2: KILL_SWITCH_* to sequencer
        if (commandType == AdminCommandType.KILL_SWITCH_SESSION.wireValue()
            || commandType == AdminCommandType.KILL_SWITCH_FIRM.wireValue()
            || commandType == AdminCommandType.KILL_SWITCH_ACCOUNT.wireValue()) {
            return routeKillSwitch(command);
        }

        // T-0190: unblock lifts the session-layer block, then is sequenced to the matching layer
        // as KILL_SWITCH_RELEASE so it reaches the command and event logs.
        if (commandType == AdminCommandType.UNBLOCK_TARGET.wireValue()) {
            return routeUnblock(command);
        }

        try {
            AdminTransport target = selectTarget(commandType);
            if (target == null) {
                return SimpleAdminResponse.notFound(command.correlationId(),
                        "No target for commandType=" + commandType);
            }
            return target.send(command);
        } catch (final AdminTimeoutException e) {
            LOG.warn("Admin command timed out: commandType={} correlationId={}",
                     commandType, command.correlationId());
            return SimpleAdminResponse.timeout(command.correlationId(), e.getMessage());
        }
    }

    /// Two-step kill switch protocol:
    /// 1. Send BLOCK_TARGET to session layer (blocks new orders from the target)
    /// 2. Send KILL_SWITCH_* to sequencer (cancels resting orders)
    private AdminResponse routeKillSwitch(final AdminCommand command) {
        // Step 1: BLOCK_TARGET to session layer
        long blockCorrelationId = correlationIdGenerator.next();
        // T-0193: carry the scope so the session layer blocks the firm / account, not session 0.
        KillSwitchScope scope = Objects.requireNonNull(KillSwitchScope.ofKillSwitch(command.commandType()));
        SimpleAdminCommand blockCommand = new SimpleAdminCommand()
            .withCommandType(AdminCommandType.BLOCK_TARGET.wireValue())
            .withParameter(scope.wireValue())
            .withSessionId(command.sessionId())
            .withFirmId(command.firmId())
            .withAccountId(command.accountId())
            .withCorrelationId(blockCorrelationId);

        AdminResponse blockResponse;
        try {
            blockResponse = sessionTransport.send(blockCommand);
        } catch (final AdminTimeoutException e) {
            LOG.warn("BLOCK_TARGET timed out during kill switch: {}", e.getMessage());
            return SimpleAdminResponse.timeout(command.correlationId(), "session (BLOCK_TARGET)");
        }

        if (blockResponse.status()
            != AdminResponseStatus.OK.wireValue()) {
            LOG.warn("BLOCK_TARGET failed with status={} during kill switch; proceeding to sequencer",
                     blockResponse.status());
            // Continue to sequencer even if block failed — cancel resting orders regardless
        }

        // Step 2: KILL_SWITCH_* to sequencer
        try {
            return sequencerTransport.send(command);
        } catch (final AdminTimeoutException e) {
            return SimpleAdminResponse.timeout(command.correlationId(), "sequencer (KILL_SWITCH)");
        }
    }

    /// Two-step unblock: session layer (lift the block), then sequencer (release record).
    private AdminResponse routeUnblock(final AdminCommand command) {
        AdminResponse sessionResponse;
        try {
            sessionResponse = sessionTransport.send(command);
        } catch (final AdminTimeoutException e) {
            return SimpleAdminResponse.timeout(command.correlationId(), "session (UNBLOCK_TARGET)");
        }
        if (sessionResponse.status() != AdminResponseStatus.OK.wireValue()) {
            return sessionResponse;
        }
        try {
            return sequencerTransport.send(command);
        } catch (final AdminTimeoutException e) {
            return SimpleAdminResponse.timeout(command.correlationId(), "sequencer (KILL_SWITCH_RELEASE)");
        }
    }

    /// T-0238: sets where `END_OF_DAY` goes: the end-of-day run of this process. Without it the
    /// command is answered "no target".
    ///
    /// @param transport the end-of-day target, or `null` for none
    public void setEndOfDayTransport(final @Nullable AdminTransport transport) {
        this.endOfDayTransport = transport;
    }

    private @Nullable AdminTransport selectTarget(final int commandType) {
        if (commandType == AdminCommandType.END_OF_DAY.wireValue()) {
            return endOfDayTransport;
        }
        // T-0587: an operator's release of a firm's breach levels, served by the session process (off a cluster
        // its decider; on a matching cluster, T-0588, queued for shard 0 and the deciding replica)
        if (commandType == AdminCommandType.BREACH_RELEASE.wireValue()) {
            return sessionTransport;
        }
        return selectByRange(commandType);
    }

    /// The target of a command by its wire value's range.
    private @Nullable AdminTransport selectByRange(final int commandType) {
        // Instrument state transitions + other sequenced commands (1–9)
        if (commandType >= 1 && commandType <= 9) {
            return sequencerTransport;
        }
        // Session-layer direct commands (10–14)
        if (commandType >= 10 && commandType <= 14) {
            return sessionTransport;
        }
        // Read-only matching queries (20–22)
        if (commandType >= 20 && commandType <= 22) {
            return matchingTransport;
        }
        // Session queries (23–25)
        if (commandType >= 23 && commandType <= 25) {
            return sessionTransport;
        }
        // Bust/correction commands (30–31) — sequenced through matching layer
        if (commandType >= 30 && commandType <= 31) {
            return sequencerTransport;
        }
        return null;
    }
}
