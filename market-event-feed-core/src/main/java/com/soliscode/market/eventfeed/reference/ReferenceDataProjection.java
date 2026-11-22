/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.reference;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.FeedSink;
import com.soliscode.market.eventfeed.Projection;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.eventfeed.StatefulProjection;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/// Projects the admin broadcast into the reference-data state tables (ADR-037 §3, T-0189):
/// `instruments`, `instrument-groups`, `firms`, `accounts`, `sessions` and `config`.
///
/// **Sources.** Entity mutations arrive as frames carrying the full post-mutation entity as
/// `ENTITY_JSON`; each one replaces the entity's row (flattened by [JsonRows]). Accounts and
/// sessions are soft-deleted by the venue (`closed` / `removed` stay in the row, matching the
/// admin REST view); instrument-group deletion removes the row. Config changes arrive as typed
/// entries: a set updates the key's `value`, a reset re-reads that key from the admin REST API
/// (the frame does not carry the default the key reverts to).
///
/// **Resync.** YAML boot seeds never reach the broadcast, so every source reset (cold start or
/// gap) and every `RESET_VENUE_STATE` clears the tables and rebuilds them from the typed admin
/// REST GETs ([AdminSnapshotSource]); the retained broadcast then replays over the fresh snapshot.
/// Every frame is a full post-mutation entity, so the replay converges on the venue's current
/// state (rows may briefly show an older version while the replay catches up). A resync that
/// cannot reach the admin API is retried from [#onTick] with exponential backoff, without
/// blocking the feed thread between attempts.
///
/// Rows carry their key columns (`id`, `groupId`, `sessionKey`, `name`; ADR-037 record rule 6).
/// Config values are rendered as strings; the key's metadata (`type`, `mutability`,
/// `takesEffect`, `requiredRole`) comes from the snapshot.
///
/// Thread safety: feed thread only.
public final class ReferenceDataProjection implements Projection<AdminBroadcastFrame.Decoded>, StatefulProjection {

    /// Row schema version of every reference-data entity.
    /// T-0290 (ADR 046): 2, an instrument's prices as decimal strings (`tick`, `lowestPrice`,
    /// `highestPrice`).
    public static final int ROW_VERSION = 2;

    private static final Logger LOG = LoggerFactory.getLogger(ReferenceDataProjection.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final long INITIAL_BACKOFF_MILLIS = 1_000L;
    private static final long MAX_BACKOFF_MILLIS = 30_000L;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final Map<Integer, AdminCommandType> BY_WIRE = byWireValue();
    private static final List<String> CONFIG_METADATA = List.of("type", "mutability", "takesEffect", "requiredRole");

    private final @Nullable AdminSnapshotSource snapshots;
    private final LongSupplier clock;
    private final Map<String, FeedRow> configRows = new HashMap<>();
    private final Set<String> pendingConfigKeys = new LinkedHashSet<>();
    private boolean resyncPending;
    private long nextAttemptMillis;
    private long backoffMillis = INITIAL_BACKOFF_MILLIS;
    private boolean warnedNoSnapshot;

    /// Creates the projection.
    ///
    /// @param snapshotsArg the admin REST snapshot source, or `null` to build the tables from the
    ///        broadcast alone (YAML boot seeds are then missing; logged once)
    /// @param clockArg epoch-millis clock, for backoff and snapshot row timestamps
    public ReferenceDataProjection(final @Nullable AdminSnapshotSource snapshotsArg, final LongSupplier clockArg) {
        this.snapshots = snapshotsArg;
        this.clock = clockArg;
    }

    @Override
    public void onSourceReset(final OpenResult reason, final FeedSink sink) {
        requestResync();
        attemptResync(clock.getAsLong(), sink);
    }

    @Override
    public void onTick(final long nowMillis, final FeedSink sink) {
        if (nowMillis < nextAttemptMillis) {
            return;
        }
        if (resyncPending) {
            attemptResync(nowMillis, sink);
        } else if (!pendingConfigKeys.isEmpty()) {
            retryConfigKeys(nowMillis, sink);
        }
    }

    @Override
    public void onRecord(final AdminBroadcastFrame.Decoded frame, final long srcSeq, final FeedSink sink) {
        AdminCommandType type = BY_WIRE.get(frame.commandType() & 0xFF);
        if (type == null) {
            return;
        }
        long ts = frame.wallClockNanos() / NANOS_PER_MILLI;
        switch (type) {
            case CREATE_INSTRUMENT, UPDATE_INSTRUMENT, HALT_INSTRUMENT_SERVICE, RESUME_INSTRUMENT_SERVICE,
                    SUSPEND_INSTRUMENT_SERVICE, UNSUSPEND_INSTRUMENT_SERVICE ->
                    upsertEntities(ReferenceEntities.INSTRUMENTS, frame, srcSeq, ts, sink);
            case CREATE_INSTRUMENT_GROUP, UPDATE_INSTRUMENT_GROUP ->
                    upsertEntities(ReferenceEntities.INSTRUMENT_GROUPS, frame, srcSeq, ts, sink);
            case DELETE_INSTRUMENT_GROUP -> deleteGroups(frame, sink);
            case CREATE_FIRM, UPDATE_FIRM, SUSPEND_FIRM, RESUME_FIRM ->
                    upsertEntities(ReferenceEntities.FIRMS, frame, srcSeq, ts, sink);
            case CREATE_ACCOUNT, UPDATE_ACCOUNT, CLOSE_ACCOUNT ->
                    upsertEntities(ReferenceEntities.ACCOUNTS, frame, srcSeq, ts, sink);
            case ADD_SESSION, UPDATE_SESSION, REMOVE_SESSION ->
                    upsertEntities(ReferenceEntities.SESSIONS, frame, srcSeq, ts, sink);
            case UPDATE_CONFIG_TYPED -> setConfig(frame, srcSeq, ts, sink);
            case RESET_CONFIG_TYPED -> resetConfig(frame, sink);
            case RESET_VENUE_STATE -> {
                requestResync();
                attemptResync(clock.getAsLong(), sink);
            }
            default -> {
                // not reference data (instrument status, kill switch, … — #190)
            }
        }
    }

    @Override
    public String stateKey() {
        return "reference-data";
    }

    /// T-0197: the config rows (their snapshot metadata is merged into later config changes), the
    /// config keys awaiting it, and whether a REST resync is still pending.
    @Override
    public byte[] saveState() {
        StateCodec out = StateCodec.writer().putBoolean(resyncPending).putInt(configRows.size());
        configRows.forEach((key, row) -> out.putString(key).putRow(row));
        out.putInt(pendingConfigKeys.size());
        pendingConfigKeys.forEach(out::putString);
        return out.toByteArray();
    }

    @Override
    public void restoreState(final byte[] state) {
        StateCodec in = StateCodec.reader(state);
        resyncPending = in.getBoolean();
        configRows.clear();
        int rows = in.getInt();
        for (int i = 0; i < rows; i++) {
            configRows.put(in.getString(), in.getRow());
        }
        pendingConfigKeys.clear();
        int keys = in.getInt();
        for (int i = 0; i < keys; i++) {
            pendingConfigKeys.add(in.getString());
        }
    }

    /// Returns whether a full resync is waiting to be retried.
    ///
    /// @return whether a full resync is waiting to be retried
    boolean resyncPending() {
        return resyncPending;
    }

    // ------------------------------------------------------------------
    // resync
    // ------------------------------------------------------------------

    private void requestResync() {
        resyncPending = true;
        nextAttemptMillis = 0L;
    }

    private void attemptResync(final long nowMillis, final FeedSink sink) {
        AdminSnapshotSource source = snapshots;
        if (source == null) {
            resyncPending = false;
            if (!warnedNoSnapshot) {
                warnedNoSnapshot = true;
                LOG.warn("no admin REST snapshot source configured: reference tables are built from the admin "
                        + "broadcast only, so YAML boot seeds are missing");
            }
            return;
        }
        Map<String, Map<String, FeedRow>> tables;
        try {
            tables = readSnapshot(source, nowMillis);
        } catch (final SnapshotUnavailableException | IllegalArgumentException | JacksonException e) {
            scheduleRetry(nowMillis, "reference-data resync", e);
            return;
        }
        for (final String entity : ReferenceEntities.ALL) {
            sink.clear(entity);
            Map<String, FeedRow> rows = Objects.requireNonNull(tables.get(entity), entity);
            rows.forEach((key, row) -> sink.upsert(entity, key, row));
        }
        configRows.clear();
        configRows.putAll(Objects.requireNonNull(tables.get(ReferenceEntities.CONFIG)));
        pendingConfigKeys.clear();
        resyncPending = false;
        backoffMillis = INITIAL_BACKOFF_MILLIS;
        LOG.info("reference data resynchronised from the admin REST API ({} rows)",
                tables.values().stream().mapToInt(Map::size).sum());
    }

    private static Map<String, Map<String, FeedRow>> readSnapshot(final AdminSnapshotSource source,
            final long ts) {
        Map<String, Map<String, FeedRow>> tables = new LinkedHashMap<>();
        tables.put(ReferenceEntities.INSTRUMENTS,
                rows(ReferenceEntities.INSTRUMENTS, source.get("/admin/instruments").path("instruments"), ts));
        tables.put(ReferenceEntities.INSTRUMENT_GROUPS, rows(ReferenceEntities.INSTRUMENT_GROUPS,
                source.get("/admin/instrument-groups").path("groups"), ts));
        tables.put(ReferenceEntities.FIRMS,
                rows(ReferenceEntities.FIRMS, source.get("/admin/firms").path("firms"), ts));
        tables.put(ReferenceEntities.ACCOUNTS,
                rows(ReferenceEntities.ACCOUNTS, source.get("/admin/accounts").path("accounts"), ts));
        tables.put(ReferenceEntities.SESSIONS,
                rows(ReferenceEntities.SESSIONS, source.get("/admin/sessions").path("sessions"), ts));
        Map<String, FeedRow> config = new LinkedHashMap<>();
        for (final JsonNode key : requireArray(source.get("/admin/config").path("keys"), "/admin/config keys")) {
            config.put(requireText(key, "name"), configRowFromRest(key, 0L, ts));
        }
        tables.put(ReferenceEntities.CONFIG, config);
        return tables;
    }

    private static Map<String, FeedRow> rows(final String entity, final JsonNode array, final long ts) {
        Map<String, FeedRow> rows = new LinkedHashMap<>();
        for (final JsonNode node : requireArray(array, entity)) {
            rows.put(keyOf(entity, node), entityRow(entity, node, 0L, ts));
        }
        return rows;
    }

    private static Iterable<JsonNode> requireArray(final JsonNode node, final String what) {
        if (!node.isArray()) {
            throw new IllegalArgumentException("admin REST response has no array for " + what);
        }
        return node;
    }

    private void scheduleRetry(final long nowMillis, final String what, final RuntimeException cause) {
        nextAttemptMillis = nowMillis + backoffMillis;
        LOG.warn("{} failed, retrying in {} ms: {}", what, backoffMillis, cause.toString());
        backoffMillis = Math.min(backoffMillis * 2, MAX_BACKOFF_MILLIS);
    }

    // ------------------------------------------------------------------
    // entities
    // ------------------------------------------------------------------

    private static void upsertEntities(final String entity, final AdminBroadcastFrame.Decoded frame,
            final long srcSeq, final long ts, final FeedSink sink) {
        for (final AdminBroadcastFrame.Entry entry : frame.entries()) {
            if (entry.typeTag() != AdminBroadcastFrame.TypeTag.ENTITY_JSON) {
                continue;
            }
            JsonNode node = JSON.readTree(entry.asEntityJson());
            sink.upsert(entity, keyOf(entity, node), entityRow(entity, node, srcSeq, ts));
        }
    }

    private static void deleteGroups(final AdminBroadcastFrame.Decoded frame, final FeedSink sink) {
        for (final AdminBroadcastFrame.Entry entry : frame.entries()) {
            if (entry.typeTag() == AdminBroadcastFrame.TypeTag.ENTITY_JSON) {
                JsonNode node = JSON.readTree(entry.asEntityJson());
                sink.delete(ReferenceEntities.INSTRUMENT_GROUPS, keyOf(ReferenceEntities.INSTRUMENT_GROUPS, node));
            }
        }
    }

    /// Returns the row key of a reference entity's JSON (`id`, `groupId`, or `<sender>/<target>`).
    ///
    /// @param entity the reference entity name
    /// @param node the entity JSON
    /// @return the row key of a reference entity's JSON
    public static String keyOf(final String entity, final JsonNode node) {
        return switch (entity) {
            case ReferenceEntities.INSTRUMENT_GROUPS -> requireText(node, "groupId");
            case ReferenceEntities.SESSIONS ->
                    requireText(node, "senderCompId") + "/" + requireText(node, "targetCompId");
            default -> requireText(node, "id");
        };
    }

    /// Returns the row for a reference entity's JSON, exactly as the projection emits it; exposed so
    /// outputs and comparison tests build rows from admin REST responses the same way.
    ///
    /// @param entity the reference entity name
    /// @param node the entity JSON
    /// @param srcSeq the source sequence envelope value
    /// @param ts the timestamp envelope value
    /// @return the row for a reference entity's JSON, exactly as the projection emits it
    public static FeedRow entityRow(final String entity, final JsonNode node, final long srcSeq, final long ts) {
        FeedRow.Builder row = FeedRow.builder(ROW_VERSION, srcSeq, ts);
        if (ReferenceEntities.SESSIONS.equals(entity)) {
            row.string(ReferenceEntities.SESSION_KEY_COLUMN, keyOf(entity, node));
        }
        return JsonRows.addFields(ReferenceEntities.INSTRUMENTS.equals(entity) ? decimalPrices(node) : node, row)
                .build();
    }

    /// T-0290 (ADR 046): an instrument's JSON with its prices as decimal strings, named as admin REST
    /// names them: `tickSize` → `tick`, `minPrice` → `lowestPrice`, `maxPrice` → `highestPrice`.
    private static JsonNode decimalPrices(final JsonNode node) {
        if (!(node instanceof ObjectNode object)) {
            return node;
        }
        ObjectNode copy = object.deepCopy();
        String[][] renamed = {{"tickSize", "tick"}, {"minPrice", "lowestPrice"}, {"maxPrice", "highestPrice"}};
        for (final String[] r : renamed) {
            JsonNode value = copy.remove(r[0]);
            if (value != null && value.isNumber() && (value.asLong() > 0 || "tick".equals(r[1]))) {
                copy.put(r[1], PriceScale.format(value.asLong()));
            }
        }
        // Feature 041: the reference data as admin REST shows it. Its derived FIX forms and the
        // `empty` flag Jackson writes for `isEmpty()` are left out, and an empty block is dropped;
        // the coupon is a decimal string.
        if (copy.get("reference") instanceof ObjectNode reference) {
            reference.remove(List.of("couponMantissa", "couponScale", "fixMaturityDate", "fixIssueDate", "empty"));
            JsonNode coupon = reference.get("couponRate");
            if (coupon != null && coupon.isNumber()) {
                reference.put("couponRate", coupon.decimalValue().stripTrailingZeros().toPlainString());
            }
            reference.properties().removeIf(e -> e.getValue().isNull());
            if (reference.isEmpty()) {
                copy.remove("reference");
            }
        }
        return copy;
    }

    private static String requireText(final JsonNode node, final String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            throw new IllegalArgumentException("entity JSON has no '" + field + "'");
        }
        return value.asString();
    }

    // ------------------------------------------------------------------
    // config
    // ------------------------------------------------------------------

    private void setConfig(final AdminBroadcastFrame.Decoded frame, final long srcSeq, final long ts,
            final FeedSink sink) {
        for (final AdminBroadcastFrame.Entry entry : frame.entries()) {
            String value = configValue(entry);
            if (value == null) {
                continue;
            }
            FeedRow row = configRowWithValue(entry.keyName(), configRows.get(entry.keyName()),
                    typeName(entry), value, srcSeq, ts);
            configRows.put(entry.keyName(), row);
            sink.upsert(ReferenceEntities.CONFIG, entry.keyName(), row);
        }
    }

    private void resetConfig(final AdminBroadcastFrame.Decoded frame, final FeedSink sink) {
        for (final AdminBroadcastFrame.Entry entry : frame.entries()) {
            pendingConfigKeys.add(entry.keyName());
        }
        retryConfigKeys(clock.getAsLong(), sink);
    }

    private void retryConfigKeys(final long nowMillis, final FeedSink sink) {
        AdminSnapshotSource source = snapshots;
        if (source == null) {
            pendingConfigKeys.clear();
            return;
        }
        for (final String key : new ArrayList<>(pendingConfigKeys)) {
            try {
                FeedRow row = configRowFromRest(source.get("/admin/config/" + key), 0L, nowMillis);
                configRows.put(key, row);
                sink.upsert(ReferenceEntities.CONFIG, key, row);
                pendingConfigKeys.remove(key);
            } catch (final SnapshotUnavailableException | IllegalArgumentException | JacksonException e) {
                scheduleRetry(nowMillis, "config reset re-read of " + key, e);
                return;
            }
        }
        backoffMillis = INITIAL_BACKOFF_MILLIS;
    }

    /// Returns the `config` row for one key of the admin REST config listing, exactly as the
    /// projection emits it.
    ///
    /// @param key one element of `GET /admin/config` `keys` (or a `GET /admin/config/{key}` body)
    /// @param srcSeq the source sequence envelope value
    /// @param ts the timestamp envelope value
    /// @return the `config` row for one key of the admin REST config listing
    public static FeedRow configRowFromRest(final JsonNode key, final long srcSeq, final long ts) {
        FeedRow.Builder row = FeedRow.builder(ROW_VERSION, srcSeq, ts).string("name", requireText(key, "name"));
        for (final String metadata : CONFIG_METADATA) {
            JsonNode value = key.path(metadata);
            if (!value.isMissingNode() && !value.isNull()) {
                row.string(metadata, value.asString());
            }
        }
        JsonNode current = key.path("currentValue");
        if (!current.isMissingNode() && !current.isNull()) {
            row.string("value", current.isContainer() ? current.toString() : current.asString());
        }
        return row.build();
    }

    private static FeedRow configRowWithValue(final String name, final @Nullable FeedRow previous,
            final String typeName, final String value, final long srcSeq, final long ts) {
        FeedRow.Builder row = FeedRow.builder(ROW_VERSION, srcSeq, ts).string("name", name);
        if (previous == null) {
            row.string("type", typeName);
        } else {
            for (final String metadata : CONFIG_METADATA) {
                Object known = previous.fields().get(metadata);
                if (known != null) {
                    row.string(metadata, known.toString());
                }
            }
        }
        return row.string("value", value).build();
    }

    private static @Nullable String configValue(final AdminBroadcastFrame.Entry entry) {
        return switch (entry.typeTag()) {
            case AdminBroadcastFrame.TypeTag.LONG -> Long.toString(entry.asLong());
            case AdminBroadcastFrame.TypeTag.INTEGER -> Integer.toString(entry.asInteger());
            case AdminBroadcastFrame.TypeTag.BOOLEAN -> Boolean.toString(entry.asBoolean());
            case AdminBroadcastFrame.TypeTag.DOUBLE -> Double.toString(entry.asDouble());
            case AdminBroadcastFrame.TypeTag.STRING, AdminBroadcastFrame.TypeTag.ENUM -> entry.asString();
            default -> null;
        };
    }

    private static String typeName(final AdminBroadcastFrame.Entry entry) {
        return switch (entry.typeTag()) {
            case AdminBroadcastFrame.TypeTag.LONG -> "Long";
            case AdminBroadcastFrame.TypeTag.INTEGER -> "Integer";
            case AdminBroadcastFrame.TypeTag.BOOLEAN -> "Boolean";
            case AdminBroadcastFrame.TypeTag.DOUBLE -> "Double";
            case AdminBroadcastFrame.TypeTag.STRING -> "String";
            default -> "Enum";
        };
    }

    private static Map<Integer, AdminCommandType> byWireValue() {
        Map<Integer, AdminCommandType> map = new HashMap<>();
        for (final AdminCommandType type : AdminCommandType.values()) {
            map.put(type.wireValue(), type);
        }
        return Map.copyOf(map);
    }
}
