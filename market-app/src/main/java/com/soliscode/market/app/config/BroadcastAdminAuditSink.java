/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.admin.AdminAuditSink;
import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.Principal;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

/// T-0192: publishes an [AdminCommandType#ADMIN_AUDIT] frame on the admin broadcast for every
/// state-changing command routed by `AdminCommandRouter` — the mutations (halt, resume, suspend,
/// auctions, kill switches and release, participant suspension, trade bust and correction) that
/// otherwise leave no record of who issued them and why. The market event feed turns these frames,
/// with the entity frames other admin mutations already publish, into the `admin-audit` topic.
///
/// Header: the command's correlation id, the wall clock, the principal (`anonymous` when unknown),
/// its roles and the reason. Entries: `command` (type name), `commandType` (wire value), the targets
/// `instrumentId`, `sessionId`, `firmId`, `accountId`, `parameter`, `fillId`, `correctedPrice`,
/// `correctedQty`, and the outcome `status`. The command-log sequence number is not included: it is
/// assigned asynchronously on the matching thread and never reaches the admin thread.
///
/// Thread safety: thread-safe; `AdminBroadcastChannel.publish` is, and each call encodes into its
/// own buffer (admin commands are rare).
public final class BroadcastAdminAuditSink implements AdminAuditSink {

    private static final Logger LOG = LoggerFactory.getLogger(BroadcastAdminAuditSink.class);
    private static final Principal UNKNOWN = new Principal("anonymous", Set.of(), null);

    private final AdminBroadcastChannel channel;
    private final Clock clock;

    /// Creates the sink.
    ///
    /// @param channelArg the admin broadcast (this process must be its writer)
    /// @param clockArg the wall clock stamped on each frame
    public BroadcastAdminAuditSink(final AdminBroadcastChannel channelArg, final Clock clockArg) {
        this.channel = channelArg;
        this.clock = clockArg;
    }

    @Override
    public void record(final AdminCommand command, final AdminResponse response) {
        Principal principal = command.principal() != null ? command.principal() : UNKNOWN;
        List<String> roles = new ArrayList<>(principal.roles());
        roles.sort(null);
        byte[] frame = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int length = AdminBroadcastFrame.encode(frame, (byte) AdminCommandType.ADMIN_AUDIT.wireValue(),
                command.correlationId(), clock.millis() * 1_000_000L, principal.name(), roles, command.reason(),
                List.of(
                        string("command", commandName(command.commandType())),
                        number("commandType", command.commandType()),
                        number("instrumentId", command.instrumentId()),
                        number("sessionId", command.sessionId()),
                        number("firmId", command.firmId()),
                        number("accountId", command.accountId()),
                        number("parameter", command.parameter()),
                        number("fillId", command.fillId()),
                        number("correctedPrice", command.correctedPrice()),
                        number("correctedQty", command.correctedQty()),
                        string("status", statusName(response.status()))));
        long index = channel.publish(frame, 0, length);
        LOG.info("ADMIN_AUDIT {} by {} reason='{}' status={} index={}", commandName(command.commandType()),
                principal.name(), command.reason(), statusName(response.status()), index);
    }

    private static AdminBroadcastFrame.Entry string(final String name, final String value) {
        return new AdminBroadcastFrame.Entry(name, AdminBroadcastFrame.TypeTag.STRING,
                AdminBroadcastFrame.encodeString(value));
    }

    private static AdminBroadcastFrame.Entry number(final String name, final long value) {
        return new AdminBroadcastFrame.Entry(name, AdminBroadcastFrame.TypeTag.LONG,
                AdminBroadcastFrame.encodeLong(value));
    }

    private static String commandName(final int wire) {
        for (final AdminCommandType type : AdminCommandType.values()) {
            if (type.wireValue() == wire) {
                return type.name();
            }
        }
        return Integer.toString(wire);
    }

    private static String statusName(final int wire) {
        for (final AdminResponseStatus status : AdminResponseStatus.values()) {
            if (status.wireValue() == wire) {
                return status.name();
            }
        }
        return Integer.toString(wire);
    }
}
