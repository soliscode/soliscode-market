/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.util.Set;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Per-record handler that decodes instrument-group `ENTITY_JSON` broadcast
/// records (commandTypes 66/67/68 — Feature 033) and applies them to a local
/// `InMemoryInstrumentGroupService` via the bypass-validation `applyGroup*`
/// hooks.
///
/// **No owned daemon thread.** `dispatch(AdminBroadcastFrame.Decoded)` is
/// invoked by whichever component owns the broadcast-channel poll loop —
/// on relay processes that's `ConfigBroadcastTailer` (see its `extraHandlers`
/// list). Sharing a single tailer thread + channel-poll avoids Chronicle
/// Queue `StoreTailer` contention.
///
/// Implements `Consumer<AdminBroadcastFrame.Decoded>` so it can be dropped
/// directly into `ConfigBroadcastTailer`'s extra-handler list.
public final class InstrumentGroupBroadcastTailer
        implements Consumer<AdminBroadcastFrame.Decoded> {

    private static final Logger LOG =
            LoggerFactory.getLogger(InstrumentGroupBroadcastTailer.class);

    private static final Set<Byte> HANDLED_COMMAND_TYPES = Set.of(
            (byte) AdminCommandType.CREATE_INSTRUMENT_GROUP.wireValue(),
            (byte) AdminCommandType.UPDATE_INSTRUMENT_GROUP.wireValue(),
            (byte) AdminCommandType.DELETE_INSTRUMENT_GROUP.wireValue());

    private final InMemoryInstrumentGroupService overlay;
    private final ObjectMapper mapper;

    /// Creates a dispatcher wired to the given overlay and mapper.
    ///
    /// @param overlayArg the local in-memory group service to apply records to
    /// @param mapperArg  Jackson mapper for entity deserialization
    public InstrumentGroupBroadcastTailer(final InMemoryInstrumentGroupService overlayArg,
                                           final ObjectMapper mapperArg) {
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
    /// outside the instrument-group range. Exceptions during entity decoding
    /// are logged but do not propagate — the caller's loop continues.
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
            LOG.warn("instrument-group.broadcast.bad-entry-count commandType={} count={}",
                    commandType, record.entries().size());
            return;
        }
        AdminBroadcastFrame.Entry entry = record.entries().get(0);
        if (entry.typeTag() != AdminBroadcastFrame.TypeTag.ENTITY_JSON) {
            LOG.warn("instrument-group.broadcast.bad-type-tag commandType={} tag={}",
                    commandType, entry.typeTag());
            return;
        }
        Principal by = new Principal(
                record.principalName(),
                Set.copyOf(record.principalRoles()),
                "replay:instrument-group");
        String json = entry.asEntityJson();

        try {
            applyRecord(commandType, json, by);
        } catch (final Exception ex) {
            LOG.error("instrument-group.broadcast.apply-failed commandType={} keyName={}",
                    commandType, entry.keyName(), ex);
        }
    }

    private void applyRecord(final byte commandType, final String json, final Principal by)
            throws JacksonException {
        int wire = commandType & 0xFF;
        if (wire == AdminCommandType.CREATE_INSTRUMENT_GROUP.wireValue()) {
            InstrumentGroup group = mapper.readValue(json, InstrumentGroup.class);
            overlay.applyGroupCreated(group, by, ChangeSource.REPLAY);
        } else if (wire == AdminCommandType.UPDATE_INSTRUMENT_GROUP.wireValue()) {
            InstrumentGroup current = mapper.readValue(json, InstrumentGroup.class);
            InstrumentGroup previous = overlay.findGroup(current.groupId()).orElse(current);
            overlay.applyGroupUpdated(previous, current, by, ChangeSource.REPLAY);
        } else if (wire == AdminCommandType.DELETE_INSTRUMENT_GROUP.wireValue()) {
            InstrumentGroup group = mapper.readValue(json, InstrumentGroup.class);
            overlay.applyGroupDeleted(group, by, ChangeSource.REPLAY);
        }
    }
}
