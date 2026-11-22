/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.audit;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.Projection;
import com.soliscode.market.eventfeed.reference.ReferenceDataProjection;
import com.soliscode.market.eventfeed.reference.ReferenceEntities;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.databind.json.JsonMapper;

/// The `admin-audit` event stream (ADR-037 §3, T-0192): one record per admin mutation, read from the
/// admin broadcast, keyed by the entity it changed.
///
/// Every mutation reaches the broadcast with its principal, roles and reason in the frame header:
/// reference-data changes as entity frames (instruments, instrument groups, firms, accounts,
/// sessions, config), market open/close and the venue reset as their own frames, and the
/// commands routed by the admin router (halt, resume, suspend, auctions, kill switches and their
/// release, participant suspension, trade bust and correction) as `ADMIN_AUDIT` frames.
///
/// Record: `auditSeq` (the broadcast queue index — the stable deduplication key; a record is
/// re-emitted after a restart from the checkpoint, never lost), `action` (the command type name),
/// `target` (also the record key: `instrument:<id>`, `session:<id>`, `firm:<id>`, `account:<id>`,
/// `fill:<id>`, `instruments:<id>` / `firms:<id>` / … for entity changes, `config:<key>`, or `venue`),
/// `principal`, `roles` (comma-joined), `reason`, `correlationId`; an `ADMIN_AUDIT` record adds the
/// command's fields (`command`, `commandType`, targets, `status`), and an entity or config change adds
/// `detail`, its entries as `name=value` joined with `; ` (entity JSON verbatim).
///
/// Stateless: nothing to save with the checkpoint.
///
/// Thread safety: feed thread only.
public final class AdminAuditProjection implements Projection<AdminBroadcastFrame.Decoded> {

    /// Event stream name.
    public static final String STREAM = "admin-audit";

    private static final Logger LOG = LoggerFactory.getLogger(AdminAuditProjection.class);
    private static final int RECORD_VERSION = 1;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Map<Integer, AdminCommandType> BY_WIRE = byWire();
    private static final List<String> TARGETS = List.of("fillId", "firmId", "accountId", "sessionId", "instrumentId");

    /// Creates the projection.
    public AdminAuditProjection() {
    }

    @Override
    public void onRecord(final AdminBroadcastFrame.Decoded frame, final long srcSeq, final FeedSink sink) {
        AdminCommandType type = BY_WIRE.get(frame.commandType() & 0xFF);
        String action = type == null ? Integer.toString(frame.commandType() & 0xFF) : type.name();
        String target = target(type, frame);
        FeedRow.Builder record = FeedRow.builder(RECORD_VERSION, srcSeq, frame.wallClockNanos() / NANOS_PER_MILLI)
                .int64("auditSeq", srcSeq)
                .string("action", action)
                .string("target", target)
                .string("principal", frame.principalName())
                .string("roles", String.join(",", frame.principalRoles()))
                .string("reason", frame.reason())
                .int64("correlationId", frame.correlationId());
        if (type == AdminCommandType.ADMIN_AUDIT) {
            for (final AdminBroadcastFrame.Entry entry : frame.entries()) {
                addEntry(record, entry);
            }
        } else {
            record.string("detail", detail(frame));
        }
        sink.append(STREAM, target, record.build());
    }

    @Override
    public String toString() {
        return "AdminAuditProjection";
    }

    /// The record key: what the mutation changed.
    private static String target(final @Nullable AdminCommandType type, final AdminBroadcastFrame.Decoded frame) {
        if (type == null) {
            return "venue";
        }
        try {
            return switch (type) {
                case ADMIN_AUDIT -> commandTarget(frame);
                case UPDATE_CONFIG_TYPED, RESET_CONFIG_TYPED -> "config:" + frame.entries().get(0).keyName();
                case CREATE_INSTRUMENT, UPDATE_INSTRUMENT, HALT_INSTRUMENT_SERVICE, RESUME_INSTRUMENT_SERVICE,
                        SUSPEND_INSTRUMENT_SERVICE, UNSUSPEND_INSTRUMENT_SERVICE ->
                        entityTarget(ReferenceEntities.INSTRUMENTS, frame);
                case CREATE_INSTRUMENT_GROUP, UPDATE_INSTRUMENT_GROUP, DELETE_INSTRUMENT_GROUP ->
                        entityTarget(ReferenceEntities.INSTRUMENT_GROUPS, frame);
                case CREATE_FIRM, UPDATE_FIRM, SUSPEND_FIRM, RESUME_FIRM ->
                        entityTarget(ReferenceEntities.FIRMS, frame);
                case CREATE_ACCOUNT, UPDATE_ACCOUNT, CLOSE_ACCOUNT -> entityTarget(ReferenceEntities.ACCOUNTS, frame);
                case ADD_SESSION, UPDATE_SESSION, REMOVE_SESSION -> entityTarget(ReferenceEntities.SESSIONS, frame);
                default -> "venue";
            };
        } catch (final RuntimeException e) {
            LOG.warn("admin-audit: no target for {} frame (correlationId {}): {}", type, frame.correlationId(),
                    e.toString());
            return "venue";
        }
    }

    /// An `ADMIN_AUDIT` frame's target: the most specific id the command carries.
    private static String commandTarget(final AdminBroadcastFrame.Decoded frame) {
        Map<String, Long> ids = new HashMap<>();
        for (final AdminBroadcastFrame.Entry entry : frame.entries()) {
            if (entry.typeTag() == AdminBroadcastFrame.TypeTag.LONG) {
                ids.put(entry.keyName(), entry.asLong());
            }
        }
        for (final String id : TARGETS) {
            long value = ids.getOrDefault(id, 0L);
            if (value > 0) {
                return id.substring(0, id.length() - 2) + ":" + value;
            }
        }
        return "venue";
    }

    private static String entityTarget(final String entity, final AdminBroadcastFrame.Decoded frame) {
        for (final AdminBroadcastFrame.Entry entry : frame.entries()) {
            if (entry.typeTag() == AdminBroadcastFrame.TypeTag.ENTITY_JSON) {
                return entity + ":" + ReferenceDataProjection.keyOf(entity, JSON.readTree(entry.asEntityJson()));
            }
        }
        return entity;
    }

    private static void addEntry(final FeedRow.Builder record, final AdminBroadcastFrame.Entry entry) {
        switch (entry.typeTag()) {
            case AdminBroadcastFrame.TypeTag.LONG -> record.int64(entry.keyName(), entry.asLong());
            case AdminBroadcastFrame.TypeTag.INTEGER -> record.int64(entry.keyName(), entry.asInteger());
            case AdminBroadcastFrame.TypeTag.BOOLEAN -> record.bool(entry.keyName(), entry.asBoolean());
            case AdminBroadcastFrame.TypeTag.DOUBLE -> record.float64(entry.keyName(), entry.asDouble());
            case AdminBroadcastFrame.TypeTag.STRING, AdminBroadcastFrame.TypeTag.ENUM ->
                    record.string(entry.keyName(), entry.asString());
            default -> {
                // entity JSON and absent markers carry no command field
            }
        }
    }

    private static String detail(final AdminBroadcastFrame.Decoded frame) {
        StringJoiner detail = new StringJoiner("; ");
        for (final AdminBroadcastFrame.Entry entry : frame.entries()) {
            detail.add(entry.keyName() + "=" + value(entry));
        }
        return detail.toString();
    }

    private static String value(final AdminBroadcastFrame.Entry entry) {
        return switch (entry.typeTag()) {
            case AdminBroadcastFrame.TypeTag.LONG -> Long.toString(entry.asLong());
            case AdminBroadcastFrame.TypeTag.INTEGER -> Integer.toString(entry.asInteger());
            case AdminBroadcastFrame.TypeTag.BOOLEAN -> Boolean.toString(entry.asBoolean());
            case AdminBroadcastFrame.TypeTag.DOUBLE -> Double.toString(entry.asDouble());
            case AdminBroadcastFrame.TypeTag.STRING, AdminBroadcastFrame.TypeTag.ENUM -> entry.asString();
            case AdminBroadcastFrame.TypeTag.ENTITY_JSON -> entry.asEntityJson();
            default -> "";
        };
    }

    private static Map<Integer, AdminCommandType> byWire() {
        Map<Integer, AdminCommandType> map = new HashMap<>();
        for (final AdminCommandType type : AdminCommandType.values()) {
            map.put(type.wireValue(), type);
        }
        return Map.copyOf(map);
    }
}
