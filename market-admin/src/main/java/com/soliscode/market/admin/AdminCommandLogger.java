/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;

/// Writes a structured log entry for every admin command and its response.
///
/// Thread-safe: delegates to SLF4J (backed by Log4j2 async appender) which
/// handles concurrent writes from REST handler threads and QFJ session threads.
///
/// Captures operator identity:
///
///   - FIX: "compId@ip:port"
///   - REST: "username@ip:port"
///
/// (Rule AD-14)
public class AdminCommandLogger {

    private static final Logger LOG = LoggerFactory.getLogger(AdminCommandLogger.class);

    /// Creates an AdminCommandLogger.
    public AdminCommandLogger() {}

    /// Logs an admin command and its response with nanosecond timestamp,
    /// operator identity, command parameters, response status, and sequence number.
    ///
    /// @param command the AdminCommand that was dispatched
    /// @param response the AdminResponse received from the target
    /// @param operatorId FIX CompID or REST source address (e.g. "ADMIN@127.0.0.1:54321")
    /// @param startNanos System.nanoTime() value recorded before sending the command
    public void log(final AdminCommand command, final AdminResponse response, final String operatorId,
                    final long startNanos) {
        long elapsedNanos = System.nanoTime() - startNanos;
        String statusName = resolveStatusName(response.status());
        String commandName = resolveCommandName(command.commandType());

        LOG.info("ADMIN_COMMAND operator={} commandType={} instrumentId={} sessionId={} " +
                 "firmId={} accountId={} correlationId={} status={} seqNo={} elapsedNanos={}",
                 operatorId, commandName, command.instrumentId(), command.sessionId(),
                 command.firmId(), command.accountId(), command.correlationId(),
                 statusName, response.sequenceNumber(), elapsedNanos);
    }

    private String resolveStatusName(final int status) {
        for (final AdminResponseStatus s : AdminResponseStatus.values()) {
            if (s.wireValue() == status) {
                return s.name();
            }
        }
        return "UNKNOWN(" + status + ")";
    }

    private String resolveCommandName(final int commandType) {
        for (final AdminCommandType t : AdminCommandType.values()) {
            if (t.wireValue() == commandType) {
                return t.name();
            }
        }
        return "UNKNOWN(" + commandType + ")";
    }
}
