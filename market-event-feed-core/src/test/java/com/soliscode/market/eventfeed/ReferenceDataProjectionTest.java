/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.eventfeed.reference.AdminSnapshotSource;
import com.soliscode.market.eventfeed.reference.ReferenceDataProjection;
import com.soliscode.market.eventfeed.reference.ReferenceEntities;
import com.soliscode.market.eventfeed.reference.SnapshotUnavailableException;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ReferenceDataProjectionTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final InMemoryFeedSink sink = new InMemoryFeedSink();
    private final FakeAdmin admin = new FakeAdmin();
    private final ReferenceDataProjection projection = new ReferenceDataProjection(admin, clock::get);

    @Test
    @DisplayName("cold start rebuilds every table from the admin snapshot with key columns")
    void coldStartRebuildsEveryTableFromTheAdminSnapshotWithKeyColumns() {
        admin.defaults();
        projection.onSourceReset(OpenResult.COLD_START, sink);

        assertThat(sink.rows(ReferenceEntities.INSTRUMENTS)).containsOnlyKeys("1");
        assertThat(sink.row(ReferenceEntities.INSTRUMENTS, "1").orElseThrow().fields())
                .containsEntry("id", 1L).containsEntry("symbol", "AAPL").containsEntry("halted", false);
        assertThat(sink.row(ReferenceEntities.INSTRUMENT_GROUPS, "g1").orElseThrow().fields())
                .containsEntry("groupId", "g1");
        assertThat(sink.rows(ReferenceEntities.FIRMS)).containsOnlyKeys("10");
        assertThat(sink.rows(ReferenceEntities.ACCOUNTS)).containsOnlyKeys("100");
        assertThat(sink.row(ReferenceEntities.SESSIONS, "S1/T1").orElseThrow().fields())
                .containsEntry("sessionKey", "S1/T1").containsEntry("firmId", 10L);
        assertThat(sink.row(ReferenceEntities.CONFIG, "market.cap").orElseThrow().fields())
                .containsEntry("name", "market.cap").containsEntry("type", "Long")
                .containsEntry("mutability", "LIVE").containsEntry("value", "250");
        assertThat(projection).extracting("resyncPending").isEqualTo(false);
    }

    @Test
    @DisplayName("entity mutations replace rows soft deletes stay and group delete removes")
    void entityMutationsReplaceRowsSoftDeletesStayAndGroupDeleteRemoves() {
        admin.defaults();
        projection.onSourceReset(OpenResult.COLD_START, sink);

        apply(AdminCommandType.HALT_INSTRUMENT_SERVICE, "1", "{\"id\":1,\"symbol\":\"AAPL\",\"halted\":true}", 5L);
        apply(AdminCommandType.CREATE_INSTRUMENT_GROUP, "g2", "{\"groupId\":\"g2\",\"name\":\"Two\"}", 6L);
        apply(AdminCommandType.DELETE_INSTRUMENT_GROUP, "g1", "{\"groupId\":\"g1\",\"name\":\"One\"}", 7L);
        apply(AdminCommandType.SUSPEND_FIRM, "10", "{\"id\":10,\"name\":\"F\",\"suspended\":true}", 8L);
        apply(AdminCommandType.CLOSE_ACCOUNT, "100", "{\"id\":100,\"firmId\":10,\"closed\":true}", 9L);
        apply(AdminCommandType.REMOVE_SESSION, "S1:T1",
                "{\"senderCompId\":\"S1\",\"targetCompId\":\"T1\",\"firmId\":10,\"removed\":true}", 10L);

        assertThat(sink.row(ReferenceEntities.INSTRUMENTS, "1").orElseThrow().fields())
                .containsEntry("halted", true).containsEntry("srcSeq", 5L).containsEntry("ts", 42L);
        assertThat(sink.rows(ReferenceEntities.INSTRUMENT_GROUPS)).containsOnlyKeys("g2");
        assertThat(sink.row(ReferenceEntities.FIRMS, "10").orElseThrow().fields()).containsEntry("suspended", true);
        assertThat(sink.row(ReferenceEntities.ACCOUNTS, "100").orElseThrow().fields()).containsEntry("closed", true);
        assertThat(sink.row(ReferenceEntities.SESSIONS, "S1/T1").orElseThrow().fields())
                .containsEntry("removed", true).containsEntry("sessionKey", "S1/T1");
    }

    /// Feature 041: an instrument's reference data is in its row as admin REST shows it, without
    /// the record's derived FIX forms; an empty block adds nothing.
    @Test
    @DisplayName("an instruments reference data is in its row without the derived fix forms")
    void anInstrumentsReferenceDataIsInItsRowWithoutTheDerivedFixForms() {
        admin.defaults();
        projection.onSourceReset(OpenResult.COLD_START, sink);
        apply(AdminCommandType.UPDATE_INSTRUMENT, "3", "{\"id\":3,\"symbol\":\"UST10Y\","
                + "\"tickSize\":3906250,\"reference\":{\"securityType\":\"TNOTE\",\"securityId\":\"91282CJL6\","
                + "\"securityIdSource\":\"CUSIP\",\"couponRate\":4.50,\"maturityDate\":\"2033-11-15\","
                + "\"issueDate\":null,\"currency\":\"USD\",\"couponMantissa\":45,\"couponScale\":1,"
                + "\"fixMaturityDate\":\"20331115\",\"fixIssueDate\":null,\"empty\":false}}", 5L);
        assertThat(sink.row(ReferenceEntities.INSTRUMENTS, "3").orElseThrow().fields())
                .containsEntry("tick", "0.00390625").containsEntry("referenceSecurityId", "91282CJL6")
                .containsEntry("referenceSecurityIdSource", "CUSIP").containsEntry("referenceCouponRate", "4.5")
                .containsEntry("referenceMaturityDate", "2033-11-15")
                .doesNotContainKeys("referenceCouponMantissa", "referenceFixMaturityDate", "referenceIssueDate");

        apply(AdminCommandType.UPDATE_INSTRUMENT, "3", "{\"id\":3,\"symbol\":\"UST10Y\","
                + "\"tickSize\":3906250,\"reference\":{\"securityType\":null,\"couponMantissa\":0,"
                + "\"couponScale\":0,\"empty\":true}}", 6L);
        assertThat(sink.row(ReferenceEntities.INSTRUMENTS, "3").orElseThrow().fields().keySet())
                .noneMatch(k -> k.startsWith("reference"));
    }

    @Test
    @DisplayName("config set keeps snapshot metadata and reset rereads the key")
    void configSetKeepsSnapshotMetadataAndResetRereadsTheKey() {
        admin.defaults();
        projection.onSourceReset(OpenResult.COLD_START, sink);

        applyConfig(AdminCommandType.UPDATE_CONFIG_TYPED, new AdminBroadcastFrame.Entry("market.cap",
                AdminBroadcastFrame.TypeTag.LONG, AdminBroadcastFrame.encodeLong(500L)), 11L);
        assertThat(sink.row(ReferenceEntities.CONFIG, "market.cap").orElseThrow().fields())
                .containsEntry("value", "500").containsEntry("mutability", "LIVE").containsEntry("type", "Long");

        applyConfig(AdminCommandType.UPDATE_CONFIG_TYPED, new AdminBroadcastFrame.Entry("market.flag",
                AdminBroadcastFrame.TypeTag.BOOLEAN, AdminBroadcastFrame.encodeBoolean(true)), 12L);
        assertThat(sink.row(ReferenceEntities.CONFIG, "market.flag").orElseThrow().fields())
                .containsEntry("value", "true").containsEntry("type", "Boolean");

        admin.put("/admin/config/market.cap", "{\"name\":\"market.cap\",\"type\":\"Long\",\"mutability\":\"LIVE\","
                + "\"takesEffect\":\"IMMEDIATE\",\"requiredRole\":\"VENUE_OPERATOR\",\"currentValue\":250}");
        applyConfig(AdminCommandType.RESET_CONFIG_TYPED, new AdminBroadcastFrame.Entry("market.cap",
                AdminBroadcastFrame.TypeTag.ABSENT, new byte[0]), 13L);
        assertThat(sink.row(ReferenceEntities.CONFIG, "market.cap").orElseThrow().fields())
                .containsEntry("value", "250");
    }

    @Test
    @DisplayName("a config set after restoring the state keeps the snapshot metadata")
    void aConfigSetAfterRestoringTheStateKeepsTheSnapshotMetadata() {
        admin.defaults();
        projection.onSourceReset(OpenResult.COLD_START, sink);
        ReferenceDataProjection restored = new ReferenceDataProjection(admin, clock::get);
        restored.restoreState(projection.saveState());

        restored.onRecord(frame(AdminCommandType.UPDATE_CONFIG_TYPED, new AdminBroadcastFrame.Entry("market.cap",
                AdminBroadcastFrame.TypeTag.LONG, AdminBroadcastFrame.encodeLong(500L))), 11L, sink);

        assertThat(sink.row(ReferenceEntities.CONFIG, "market.cap").orElseThrow().fields())
                .containsEntry("value", "500").containsEntry("mutability", "LIVE").containsEntry("type", "Long");
        assertThat(restored).extracting("resyncPending").isEqualTo(false);
    }

    @Test
    @DisplayName("an unreachable admin api is retried with backoff without touching the tables")
    void anUnreachableAdminApiIsRetriedWithBackoffWithoutTouchingTheTables() {
        admin.unavailable = true;
        projection.onSourceReset(OpenResult.COLD_START, sink);
        assertThat(sink.rows(ReferenceEntities.INSTRUMENTS)).isEmpty();
        assertThat(projection).extracting("resyncPending").isEqualTo(true);

        int calls = admin.calls.get();
        projection.onTick(clock.get() + 500L, sink);
        assertThat(admin.calls.get()).as("still backing off").isEqualTo(calls);

        admin.unavailable = false;
        admin.defaults();
        projection.onTick(clock.get() + 1_000L, sink);
        assertThat(sink.rows(ReferenceEntities.INSTRUMENTS)).containsOnlyKeys("1");
        assertThat(projection).extracting("resyncPending").isEqualTo(false);
    }

    @Test
    @DisplayName("a venue reset resynchronises every table")
    void aVenueResetResynchronisesEveryTable() {
        admin.defaults();
        projection.onSourceReset(OpenResult.COLD_START, sink);
        apply(AdminCommandType.CREATE_FIRM, "11", "{\"id\":11,\"name\":\"G\"}", 5L);
        assertThat(sink.rows(ReferenceEntities.FIRMS)).containsOnlyKeys("10", "11");

        applyConfig(AdminCommandType.RESET_VENUE_STATE, new AdminBroadcastFrame.Entry("reset",
                AdminBroadcastFrame.TypeTag.ABSENT, new byte[0]), 6L);
        assertThat(sink.rows(ReferenceEntities.FIRMS)).containsOnlyKeys("10");
    }

    @Test
    @DisplayName("snapshot then replaying the retained broadcast converges on the snapshot state")
    void snapshotThenReplayingTheRetainedBroadcastConvergesOnTheSnapshotState() {
        admin.defaults();
        admin.put("/admin/firms", "{\"firms\":[{\"id\":10,\"name\":\"F-v2\",\"suspended\":false}]}");
        projection.onSourceReset(OpenResult.COLD_START, sink);
        Map<String, FeedRow> snapshot = contentOf(ReferenceEntities.FIRMS);

        apply(AdminCommandType.CREATE_FIRM, "10", "{\"id\":10,\"name\":\"F-v1\",\"suspended\":false}", 1L);
        apply(AdminCommandType.UPDATE_FIRM, "10", "{\"id\":10,\"name\":\"F-v2\",\"suspended\":false}", 2L);

        assertThat(contentOf(ReferenceEntities.FIRMS)).isEqualTo(snapshot);
    }

    @Test
    @DisplayName("without an admin api tables come from the broadcast alone")
    void withoutAnAdminApiTablesComeFromTheBroadcastAlone() {
        ReferenceDataProjection broadcastOnly = new ReferenceDataProjection(null, clock::get);
        broadcastOnly.onSourceReset(OpenResult.COLD_START, sink);
        broadcastOnly.onRecord(frame(AdminCommandType.CREATE_FIRM,
                entity("11", "{\"id\":11,\"name\":\"G\"}")), 3L, sink);
        broadcastOnly.onRecord(frame(AdminCommandType.RESET_CONFIG_TYPED,
                new AdminBroadcastFrame.Entry("k", AdminBroadcastFrame.TypeTag.ABSENT, new byte[0])), 4L, sink);
        broadcastOnly.onTick(clock.get() + 60_000L, sink);
        broadcastOnly.onRecord(frame(AdminCommandType.MARKET_STATE_OPEN,
                new AdminBroadcastFrame.Entry("m", AdminBroadcastFrame.TypeTag.ABSENT, new byte[0])), 5L, sink);

        assertThat(sink.rows(ReferenceEntities.FIRMS)).containsOnlyKeys("11");
        assertThat(sink.rows(ReferenceEntities.CONFIG)).isEmpty();
    }

    @Test
    @Tag("unit")
    @DisplayName("a config value of each type is a row with its type name, and an entity value is no config")
    void aConfigValueOfEachTypeIsARowWithItsTypeName() {
        ReferenceDataProjection broadcastOnly = new ReferenceDataProjection(null, clock::get);
        broadcastOnly.onSourceReset(OpenResult.COLD_START, sink);
        List<AdminBroadcastFrame.Entry> entries = List.of(
                new AdminBroadcastFrame.Entry("a", AdminBroadcastFrame.TypeTag.INTEGER,
                        AdminBroadcastFrame.encodeInteger(3)),
                new AdminBroadcastFrame.Entry("b", AdminBroadcastFrame.TypeTag.DOUBLE,
                        AdminBroadcastFrame.encodeDouble(0.5)),
                new AdminBroadcastFrame.Entry("c", AdminBroadcastFrame.TypeTag.STRING,
                        AdminBroadcastFrame.encodeString("x")),
                new AdminBroadcastFrame.Entry("d", AdminBroadcastFrame.TypeTag.ENUM,
                        AdminBroadcastFrame.encodeString("BUY")),
                entity("e", "{\"id\":1}"));
        for (final AdminBroadcastFrame.Entry entry : entries) {
            broadcastOnly.onRecord(frame(AdminCommandType.UPDATE_CONFIG_TYPED, entry), 3L, sink);
        }

        Map<String, FeedRow> config = sink.rows(ReferenceEntities.CONFIG);
        assertThat(config).containsOnlyKeys("a", "b", "c", "d");
        assertThat(config.get("a").fields()).containsEntry("value", "3").containsEntry("type", "Integer");
        assertThat(config.get("b").fields()).containsEntry("value", "0.5").containsEntry("type", "Double");
        assertThat(config.get("c").fields()).containsEntry("value", "x").containsEntry("type", "String");
        assertThat(config.get("d").fields()).containsEntry("value", "BUY").containsEntry("type", "Enum");
    }

    @Test
    @Tag("unit")
    @DisplayName("a config row from admin rest keeps the metadata it has, and a list value as json")
    void aConfigRowFromAdminRestKeepsTheMetadataItHas() {
        FeedRow listed = ReferenceDataProjection.configRowFromRest(JSON.readTree(
                "{\"name\":\"k\",\"type\":\"List\",\"mutability\":null,\"currentValue\":[1,2]}"), 4L, 5L);
        assertThat(listed.fields()).containsEntry("name", "k").containsEntry("type", "List")
                .containsEntry("value", "[1,2]").doesNotContainKeys("mutability", "takesEffect");

        FeedRow bare = ReferenceDataProjection.configRowFromRest(JSON.readTree("{\"name\":\"j\"}"), 4L, 5L);
        assertThat(bare.fields()).containsEntry("name", "j").doesNotContainKeys("type", "value");
    }

    @Test
    @Tag("unit")
    @DisplayName("an instrument's prices are decimal strings only where set, a zero tick included")
    void anInstrumentsPricesAreDecimalStringsOnlyWhereSet() {
        FeedRow row = ReferenceDataProjection.entityRow(ReferenceEntities.INSTRUMENTS, JSON.readTree(
                "{\"id\":1,\"tickSize\":0,\"minPrice\":0,\"maxPrice\":\"open\"}"), 1L, 2L);
        assertThat(row.fields()).containsKey("tick").containsEntry("id", 1L)
                .doesNotContainKeys("tickSize", "minPrice", "maxPrice", "lowestPrice", "highestPrice");

        JsonNode notAnObject = JSON.readTree("\"UST10Y\"");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ReferenceDataProjection.entityRow(ReferenceEntities.INSTRUMENTS, notAnObject,
                        1L, 2L));
    }

    private void apply(final AdminCommandType type, final String key, final String json, final long srcSeq) {
        projection.onRecord(frame(type, entity(key, json)), srcSeq, sink);
    }

    private void applyConfig(final AdminCommandType type, final AdminBroadcastFrame.Entry entry, final long srcSeq) {
        projection.onRecord(frame(type, entry), srcSeq, sink);
    }

    private static AdminBroadcastFrame.Entry entity(final String key, final String json) {
        return new AdminBroadcastFrame.Entry(key, AdminBroadcastFrame.TypeTag.ENTITY_JSON,
                AdminBroadcastFrame.encodeEntityJson(json));
    }

    private static AdminBroadcastFrame.Decoded frame(final AdminCommandType type,
            final AdminBroadcastFrame.Entry entry) {
        byte[] buffer = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int length = AdminBroadcastFrame.encode(buffer, (byte) type.wireValue(), 1L, 42_000_000L, "ops",
                List.of("VENUE_OPERATOR"), "test", List.of(entry));
        return AdminBroadcastFrame.decode(buffer, 0, length);
    }

    private Map<String, FeedRow> contentOf(final String entity) {
        Map<String, FeedRow> content = new LinkedHashMap<>();
        sink.rows(entity).forEach((key, row) -> {
            FeedRow.Builder stripped = FeedRow.builder(1, 0L, 0L);
            row.fields().forEach((name, value) -> {
                if (!name.equals("v") && !name.equals("srcSeq") && !name.equals("ts")) {
                    stripped.string(name, String.valueOf(value));
                }
            });
            content.put(key, stripped.build());
        });
        return content;
    }

    /// An in-memory admin API.
    private static final class FakeAdmin implements AdminSnapshotSource {

        private final Map<String, JsonNode> responses = new HashMap<>();
        private final AtomicInteger calls = new AtomicInteger();
        private volatile boolean unavailable;

        void defaults() {
            put("/admin/instruments", "{\"instruments\":[{\"id\":1,\"symbol\":\"AAPL\",\"halted\":false}]}");
            put("/admin/instrument-groups", "{\"groups\":[{\"groupId\":\"g1\",\"name\":\"One\"}]}");
            put("/admin/firms", "{\"firms\":[{\"id\":10,\"name\":\"F\",\"suspended\":false}]}");
            put("/admin/accounts", "{\"accounts\":[{\"id\":100,\"firmId\":10,\"closed\":false}]}");
            put("/admin/sessions", "{\"sessions\":[{\"senderCompId\":\"S1\",\"targetCompId\":\"T1\",\"firmId\":10}]}");
            put("/admin/config", "{\"keys\":[{\"name\":\"market.cap\",\"type\":\"Long\",\"mutability\":\"LIVE\","
                    + "\"takesEffect\":\"IMMEDIATE\",\"requiredRole\":\"VENUE_OPERATOR\",\"currentValue\":250}]}");
        }

        void put(final String path, final String json) {
            responses.put(path, JSON.readTree(json));
        }

        @Override
        public JsonNode get(final String path) {
            calls.incrementAndGet();
            if (unavailable) {
                throw new SnapshotUnavailableException("admin API down");
            }
            JsonNode response = responses.get(path);
            if (response == null) {
                throw new SnapshotUnavailableException("no response for " + path);
            }
            return response;
        }
    }
}
