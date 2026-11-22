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
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Per-record handler that decodes instrument `ENTITY_JSON` broadcast records
/// (commandTypes 60–65) and applies them to a local
/// `InMemoryInstrumentService` via the bypass-validation `apply*` hooks.
/// Feature 031 Phase 5.
///
/// **No owned daemon thread.** `dispatch(AdminBroadcastFrame.Decoded)` is
/// invoked by whichever component owns the broadcast-channel poll loop —
/// on relay processes that's `ConfigBroadcastTailer` (see its
/// `extraHandlers` list). Sharing a single tailer thread + channel-poll
/// avoids Chronicle Queue `StoreTailer` contention.
///
/// Implements `Consumer<AdminBroadcastFrame.Decoded>` so it can be dropped
/// directly into `ConfigBroadcastTailer`'s extra-handler list.
public final class InstrumentBroadcastTailer
        implements Consumer<AdminBroadcastFrame.Decoded> {

    private static final Logger LOG = LoggerFactory.getLogger(InstrumentBroadcastTailer.class);

    private static final Set<Byte> HANDLED_COMMAND_TYPES = Set.of(
            (byte) AdminCommandType.CREATE_INSTRUMENT.wireValue(),
            (byte) AdminCommandType.UPDATE_INSTRUMENT.wireValue(),
            (byte) AdminCommandType.HALT_INSTRUMENT_SERVICE.wireValue(),
            (byte) AdminCommandType.RESUME_INSTRUMENT_SERVICE.wireValue(),
            (byte) AdminCommandType.SUSPEND_INSTRUMENT_SERVICE.wireValue(),
            (byte) AdminCommandType.UNSUSPEND_INSTRUMENT_SERVICE.wireValue());

    private final InMemoryInstrumentService overlay;
    private final ObjectMapper mapper;

    /// Creates a dispatcher wired to the given overlay + mapper.
    ///
    /// @param overlayArg the local `InMemoryInstrumentService` to apply records to
    /// @param mapperArg  Jackson mapper for entity deserialization
    public InstrumentBroadcastTailer(final InMemoryInstrumentService overlayArg, final ObjectMapper mapperArg) {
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
    /// outside the instrument range. Exceptions during entity decoding are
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
            LOG.warn("instrument.broadcast.bad-entry-count commandType={} count={}",
                    commandType, record.entries().size());
            return;
        }
        AdminBroadcastFrame.Entry entry = record.entries().get(0);
        if (entry.typeTag() != AdminBroadcastFrame.TypeTag.ENTITY_JSON) {
            LOG.warn("instrument.broadcast.bad-type-tag commandType={} tag={}",
                    commandType, entry.typeTag());
            return;
        }
        Principal by = new Principal(
                record.principalName(),
                Set.copyOf(record.principalRoles()),
                "replay:instrument");
        String json = entry.asEntityJson();

        try {
            applyRecord(commandType, json, by, record.reason());
        } catch (final Exception ex) {
            LOG.error("instrument.broadcast.apply-failed commandType={} keyName={}",
                    commandType, entry.keyName(), ex);
        }
    }

    private void applyRecord(final byte commandType, final String json, final Principal by, final String reason)
            throws JacksonException {
        int wire = commandType & 0xFF;
        if (wire == AdminCommandType.CREATE_INSTRUMENT.wireValue()) {
            Instrument instrument = mapper.readValue(json, Instrument.class);
            overlay.applyInstrumentCreated(instrument, by);
        } else if (wire == AdminCommandType.UPDATE_INSTRUMENT.wireValue()) {
            Instrument current = mapper.readValue(json, Instrument.class);
            Instrument previous = overlay.findInstrument(current.id()).orElse(current);
            overlay.applyInstrumentUpdated(previous, current, by);
        } else if (wire == AdminCommandType.HALT_INSTRUMENT_SERVICE.wireValue()) {
            Instrument instrument = mapper.readValue(json, Instrument.class);
            overlay.applyInstrumentHalted(instrument, by, reason);
        } else if (wire == AdminCommandType.RESUME_INSTRUMENT_SERVICE.wireValue()) {
            Instrument instrument = mapper.readValue(json, Instrument.class);
            overlay.applyInstrumentResumed(instrument, by, reason);
        } else if (wire == AdminCommandType.SUSPEND_INSTRUMENT_SERVICE.wireValue()) {
            Instrument instrument = mapper.readValue(json, Instrument.class);
            overlay.applyInstrumentSuspended(instrument, by, reason);
        } else if (wire == AdminCommandType.UNSUSPEND_INSTRUMENT_SERVICE.wireValue()) {
            Instrument instrument = mapper.readValue(json, Instrument.class);
            overlay.applyInstrumentUnsuspended(instrument, by, reason);
        }
    }
}
