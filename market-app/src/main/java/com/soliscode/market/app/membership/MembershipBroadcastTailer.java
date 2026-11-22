/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.membership;

import java.util.Set;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Per-record handler that decodes membership `ENTITY_JSON` broadcast
/// records (commandTypes 50–56) and applies them to a local
/// [InMemoryMembershipService] via the bypass-validation `apply*` hooks.
/// Feature 031 Phase 3b.2.
///
/// **No owned daemon thread.** `dispatch(AdminBroadcastFrame.Decoded)` is
/// invoked by whichever component owns the broadcast-channel poll loop —
/// on relay processes that's `ConfigBroadcastTailer` (see the
/// `extraHandlers` list it accepts). Sharing a single tailer thread +
/// channel-poll avoids Chronicle Queue `StoreTailer` contention that
/// occurred in the Phase 3b.1 prototype where each service had its own
/// daemon tailer.
///
/// Implements `Consumer<AdminBroadcastFrame.Decoded>` so it can be dropped
/// directly into `ConfigBroadcastTailer`'s extra-handler list.
public final class MembershipBroadcastTailer
        implements Consumer<AdminBroadcastFrame.Decoded> {

    private static final Logger LOG = LoggerFactory.getLogger(MembershipBroadcastTailer.class);

    private static final Set<Byte> HANDLED_COMMAND_TYPES = Set.of(
            (byte) AdminCommandType.CREATE_FIRM.wireValue(),
            (byte) AdminCommandType.UPDATE_FIRM.wireValue(),
            (byte) AdminCommandType.SUSPEND_FIRM.wireValue(),
            (byte) AdminCommandType.RESUME_FIRM.wireValue(),
            (byte) AdminCommandType.CREATE_ACCOUNT.wireValue(),
            (byte) AdminCommandType.UPDATE_ACCOUNT.wireValue(),
            (byte) AdminCommandType.CLOSE_ACCOUNT.wireValue(),
            (byte) AdminCommandType.ADD_SESSION.wireValue(),
            (byte) AdminCommandType.UPDATE_SESSION.wireValue(),
            (byte) AdminCommandType.REMOVE_SESSION.wireValue());

    private final InMemoryMembershipService overlay;
    private final ObjectMapper mapper;

    /// Creates a dispatcher wired to the given overlay + mapper.
    ///
    /// @param overlayArg the local `InMemoryMembershipService` to apply records to
    /// @param mapperArg  Jackson mapper for entity deserialization
    public MembershipBroadcastTailer(final InMemoryMembershipService overlayArg, final ObjectMapper mapperArg) {
        if (overlayArg == null) {
            throw new IllegalArgumentException("overlay is required");
        }
        if (mapperArg == null) {
            throw new IllegalArgumentException("mapper is required");
        }
        this.overlay = overlayArg;
        this.mapper = mapperArg;
    }

    /// Dispatches a single admin-broadcast record. No-op for command types
    /// outside the membership range. Exceptions during entity decoding are
    /// logged but do not propagate — the caller's loop continues.
    ///
    /// @param record a decoded admin-broadcast record
    @Override
    public void accept(final AdminBroadcastFrame.Decoded record) {
        dispatch(record);
    }

    /// Same as `accept` but with an intention-revealing name.
    ///
    /// @param record decoded admin-broadcast record
    public void dispatch(final AdminBroadcastFrame.Decoded record) {
        byte commandType = record.commandType();
        if (!HANDLED_COMMAND_TYPES.contains(commandType)) {
            return;
        }
        if (record.entries().size() != 1) {
            LOG.warn("membership.broadcast.bad-entry-count commandType={} count={}",
                    commandType, record.entries().size());
            return;
        }
        AdminBroadcastFrame.Entry entry = record.entries().get(0);
        if (entry.typeTag() != AdminBroadcastFrame.TypeTag.ENTITY_JSON) {
            LOG.warn("membership.broadcast.bad-type-tag commandType={} tag={}",
                    commandType, entry.typeTag());
            return;
        }
        Principal by = new Principal(
                record.principalName(),
                Set.copyOf(record.principalRoles()),
                "replay:membership");
        String json = entry.asEntityJson();

        try {
            applyRecord(commandType, json, by, record.reason());
        } catch (final Exception ex) {
            LOG.error("membership.broadcast.apply-failed commandType={} keyName={}",
                    commandType, entry.keyName(), ex);
        }
    }

    private void applyRecord(final byte commandType, final String json, final Principal by, final String reason)
            throws JacksonException {
        int wire = commandType & 0xFF;
        if (wire == AdminCommandType.CREATE_FIRM.wireValue()) {
            Firm firm = mapper.readValue(json, Firm.class);
            overlay.applyFirmCreated(firm, by);
        } else if (wire == AdminCommandType.UPDATE_FIRM.wireValue()) {
            Firm current = mapper.readValue(json, Firm.class);
            Firm previous = overlay.findFirm(current.id()).orElse(current);
            overlay.applyFirmUpdated(previous, current, by);
        } else if (wire == AdminCommandType.SUSPEND_FIRM.wireValue()) {
            Firm firm = mapper.readValue(json, Firm.class);
            overlay.applyFirmSuspended(firm, by, reason);
        } else if (wire == AdminCommandType.RESUME_FIRM.wireValue()) {
            Firm firm = mapper.readValue(json, Firm.class);
            overlay.applyFirmResumed(firm, by, reason);
        } else if (wire == AdminCommandType.CREATE_ACCOUNT.wireValue()) {
            Account account = mapper.readValue(json, Account.class);
            overlay.applyAccountCreated(account, by);
        } else if (wire == AdminCommandType.UPDATE_ACCOUNT.wireValue()) {
            Account current = mapper.readValue(json, Account.class);
            Account previous = overlay.findAccount(current.id()).orElse(current);
            overlay.applyAccountUpdated(previous, current, by);
        } else if (wire == AdminCommandType.CLOSE_ACCOUNT.wireValue()) {
            Account account = mapper.readValue(json, Account.class);
            overlay.applyAccountClosed(account, by, reason);
        } else if (wire == AdminCommandType.ADD_SESSION.wireValue()) {
            Session session = mapper.readValue(json, Session.class);
            overlay.applySessionAdded(session, by);
        } else if (wire == AdminCommandType.UPDATE_SESSION.wireValue()) {
            Session current = mapper.readValue(json, Session.class);
            Session previous = overlay.findSession(
                    current.senderCompId(), current.targetCompId()).orElse(current);
            overlay.applySessionUpdated(previous, current, by);
        } else if (wire == AdminCommandType.REMOVE_SESSION.wireValue()) {
            Session session = mapper.readValue(json, Session.class);
            overlay.applySessionRemoved(session, by, reason);
        }
    }
}
