/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.transport.admin.AdminTransport;

/// Queries blocked targets on startup for partial kill switch detection.
///
/// Calls QUERY_BLOCKED on the session layer at startup; emits WARN per
/// blocked target (Rule KS-15). This allows operators to see the state of
/// any partial kill switch that was applied before a restart.
public class AdminStartupChecker {

    private static final Logger LOG = LoggerFactory.getLogger(AdminStartupChecker.class);

    private final AdminTransport sessionTransport;
    private final AdminCorrelationIdGenerator correlationIdGenerator;

    /// Creates the startup checker.
    ///
    /// @param sessionTransportArg transport to the session layer for blocked-target queries
    /// @param correlationIdGeneratorArg generator for command correlation IDs
    public AdminStartupChecker(
            final AdminTransport sessionTransportArg,
            final AdminCorrelationIdGenerator correlationIdGeneratorArg) {
        this.sessionTransport = sessionTransportArg;
        this.correlationIdGenerator = correlationIdGeneratorArg;
    }

    /// Queries the session layer for any blocked targets and logs warnings.
    /// Called once at startup by AdminConfiguration (initMethod).
    public void check() {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand queryCommand = new SimpleAdminCommand(
            AdminCommandType.QUERY_BLOCKED.wireValue(), -1, correlationId);

        try {
            AdminResponse response = sessionTransport.send(queryCommand);
            if (response.status() == AdminResponseStatus.OK.wireValue()) {
                String payload = response.payload();
                if (payload != null && !payload.isBlank()
                        && !payload.equals("[]") && !payload.equals("{}")) {
                    LOG.warn("KS-15: Blocked targets detected on startup: {}", payload);
                } else {
                    LOG.info("AdminStartupChecker: no blocked targets found");
                }
            } else {
                LOG.warn("AdminStartupChecker: QUERY_BLOCKED returned status={}", response.status());
            }
        } catch (final Exception e) {
            LOG.warn("AdminStartupChecker: failed to query blocked targets: {}", e.getMessage());
        }
    }
}
