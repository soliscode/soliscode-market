/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.audit;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;
import com.soliscode.market.transport.admin.AdminBroadcastFrame.Entry;
import com.soliscode.market.transport.admin.AdminBroadcastFrame.TypeTag;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0192 — the `admin-audit` records: one per admin mutation frame, keyed by what it changed, with
/// the principal, roles and reason from the frame header.
class AdminAuditProjectionTest {

    private static final long WALL_NANOS = 1_790_000_000_000L * 1_000_000L;

    private final InMemoryFeedSink sink = new InMemoryFeedSink();
    private final AdminAuditProjection projection = new AdminAuditProjection();

    @Test
    @DisplayName("an admin audit frame is recorded with its command fields keyed by its target")
    void anAdminAuditFrameIsRecordedWithItsCommandFieldsKeyedByItsTarget() {
        projection.onRecord(frame(AdminCommandType.ADMIN_AUDIT, "alice", "halted for news", List.of(
                string("command", "KILL_SWITCH_FIRM"), number("commandType", 8), number("instrumentId", 0),
                number("sessionId", 0), number("firmId", 42), number("accountId", 0), number("fillId", 0),
                string("status", "OK"))), 17L, sink);

        InMemoryFeedSink.Event event = only();
        assertThat(event.key()).isEqualTo("firm:42");
        Map<String, Object> r = event.record().fields();
        assertThat(r).containsEntry("auditSeq", 17L).containsEntry("action", "ADMIN_AUDIT")
                .containsEntry("target", "firm:42").containsEntry("principal", "alice")
                .containsEntry("roles", "RISK,VENUE_OPERATOR").containsEntry("reason", "halted for news")
                .containsEntry("correlationId", 9L).containsEntry("command", "KILL_SWITCH_FIRM")
                .containsEntry("commandType", 8L).containsEntry("firmId", 42L).containsEntry("status", "OK")
                .containsEntry("ts", 1_790_000_000_000L);
    }

    @Test
    @DisplayName("the most specific target is the key")
    void theMostSpecificTargetIsTheKey() {
        projection.onRecord(frame(AdminCommandType.ADMIN_AUDIT, "bob", "bad print", List.of(
                string("command", "BUST_TRADE"), number("instrumentId", 1), number("fillId", 5L << 20 | 1))),
                1L, sink);
        projection.onRecord(frame(AdminCommandType.ADMIN_AUDIT, "bob", "news", List.of(
                string("command", "HALT_INSTRUMENT"), number("instrumentId", 3), number("fillId", 0))), 2L, sink);
        projection.onRecord(frame(AdminCommandType.ADMIN_AUDIT, "bob", "open", List.of(
                string("command", "MARKET_STATE_OPEN"), number("instrumentId", -1))), 3L, sink);

        assertThat(sink.events(AdminAuditProjection.STREAM)).extracting(InMemoryFeedSink.Event::key)
                .containsExactly("fill:" + (5L << 20 | 1), "instrument:3", "venue");
    }

    @Test
    @DisplayName("entity and config changes are recorded with their detail")
    void entityAndConfigChangesAreRecordedWithTheirDetail() {
        projection.onRecord(frame(AdminCommandType.UPDATE_CONFIG_TYPED, "carol", "tighten", List.of(
                number("risk.max-order-qty", 500))), 5L, sink);
        projection.onRecord(frame(AdminCommandType.SUSPEND_FIRM, "carol", "margin call", List.of(
                new Entry("firm", TypeTag.ENTITY_JSON,
                        "{\"id\":7,\"name\":\"Acme\"}".getBytes(StandardCharsets.UTF_8)))), 6L, sink);
        projection.onRecord(frame(AdminCommandType.MARKET_STATE_OPEN, "trading-scheduler", "bootstrap", List.of(
                new Entry("market.state", TypeTag.BOOLEAN, AdminBroadcastFrame.encodeBoolean(true)))), 7L, sink);

        List<InMemoryFeedSink.Event> events = sink.events(AdminAuditProjection.STREAM);
        assertThat(events).extracting(InMemoryFeedSink.Event::key)
                .containsExactly("config:risk.max-order-qty", "firms:7", "venue");
        assertThat(events.get(0).record().fields()).containsEntry("detail", "risk.max-order-qty=500")
                .containsEntry("action", "UPDATE_CONFIG_TYPED").containsEntry("reason", "tighten");
        assertThat(events.get(1).record().fields()).containsEntry("detail", "firm={\"id\":7,\"name\":\"Acme\"}")
                .containsEntry("principal", "carol");
        assertThat(events.get(2).record().fields()).containsEntry("action", "MARKET_STATE_OPEN")
                .containsEntry("detail", "market.state=true");
    }

    @Test
    @Tag("unit")
    @DisplayName("each entity's changes are keyed by the entity and its id")
    void eachEntitysChangesAreKeyedByTheEntityAndItsId() {
        projection.onRecord(frame(AdminCommandType.CREATE_INSTRUMENT, "dan", "list", List.of(
                json("instrument", "{\"id\":5,\"symbol\":\"UST10Y\"}"))), 1L, sink);
        projection.onRecord(frame(AdminCommandType.UPDATE_INSTRUMENT_GROUP, "dan", "tidy", List.of(
                json("group", "{\"groupId\":\"BONDS\"}"))), 2L, sink);
        projection.onRecord(frame(AdminCommandType.CLOSE_ACCOUNT, "dan", "left", List.of(
                json("account", "{\"id\":11}"))), 3L, sink);
        projection.onRecord(frame(AdminCommandType.ADD_SESSION, "dan", "onboard", List.of(
                json("session", "{\"senderCompId\":\"CLIENT1\",\"targetCompId\":\"MARKET\"}"))), 4L, sink);
        projection.onRecord(frame(AdminCommandType.RESUME_FIRM, "dan", "paid", List.of(
                number("firmId", 7))), 5L, sink);

        assertThat(sink.events(AdminAuditProjection.STREAM)).extracting(InMemoryFeedSink.Event::key)
                .containsExactly("instruments:5", "instrument-groups:BONDS", "accounts:11",
                        "sessions:CLIENT1/MARKET", "firms");
    }

    @Test
    @Tag("unit")
    @DisplayName("an unknown command and an entity with no id are keyed venue")
    void anUnknownCommandAndAnEntityWithNoIdAreKeyedVenue() {
        byte[] buffer = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int length = AdminBroadcastFrame.encode(buffer, (byte) 200, 9L, WALL_NANOS, "eve", List.of(), "probe",
                List.of(number("x", 1)));
        projection.onRecord(AdminBroadcastFrame.decode(buffer, 0, length), 1L, sink);
        projection.onRecord(frame(AdminCommandType.CREATE_FIRM, "eve", "new",
                List.of(json("firm", "{\"name\":\"G\"}"))), 2L, sink);

        List<InMemoryFeedSink.Event> events = sink.events(AdminAuditProjection.STREAM);
        assertThat(events).extracting(InMemoryFeedSink.Event::key).containsExactly("venue", "venue");
        assertThat(events.get(0).record().fields()).containsEntry("action", "200").containsEntry("detail", "x=1")
                .containsEntry("roles", "");
        assertThat(events.get(1).record().fields()).containsEntry("action", "CREATE_FIRM")
                .containsEntry("detail", "firm={\"name\":\"G\"}");
    }

    @Test
    @Tag("unit")
    @DisplayName("every type of field is recorded on an admin audit frame and shown in another's detail")
    void everyTypeOfFieldIsRecordedAndShown() {
        List<Entry> entries = List.of(
                new Entry("count", TypeTag.INTEGER, AdminBroadcastFrame.encodeInteger(3)),
                new Entry("forced", TypeTag.BOOLEAN, AdminBroadcastFrame.encodeBoolean(true)),
                new Entry("ratio", TypeTag.DOUBLE, AdminBroadcastFrame.encodeDouble(0.5)),
                new Entry("side", TypeTag.ENUM, AdminBroadcastFrame.encodeString("BUY")),
                string("note", "n"),
                json("firm", "{\"id\":7}"),
                new Entry("cleared", TypeTag.ABSENT, new byte[0]));
        projection.onRecord(frame(AdminCommandType.ADMIN_AUDIT, "fay", "audit", entries), 1L, sink);
        projection.onRecord(frame(AdminCommandType.MARKET_STATE_OPEN, "fay", "open", entries), 2L, sink);

        List<InMemoryFeedSink.Event> events = sink.events(AdminAuditProjection.STREAM);
        assertThat(events.get(0).record().fields()).containsEntry("count", 3L).containsEntry("forced", true)
                .containsEntry("ratio", 0.5).containsEntry("side", "BUY").containsEntry("note", "n")
                .doesNotContainKeys("firm", "cleared", "detail");
        assertThat(events.get(1).record().fields()).containsEntry("detail",
                "count=3; forced=true; ratio=0.5; side=BUY; note=n; firm={\"id\":7}; cleared=");
    }

    private static Entry json(final String name, final String value) {
        return new Entry(name, TypeTag.ENTITY_JSON, value.getBytes(StandardCharsets.UTF_8));
    }

    private InMemoryFeedSink.Event only() {
        assertThat(sink.events(AdminAuditProjection.STREAM)).hasSize(1);
        return sink.events(AdminAuditProjection.STREAM).get(0);
    }

    private static AdminBroadcastFrame.Decoded frame(final AdminCommandType type, final String principal,
            final String reason, final List<Entry> entries) {
        byte[] buffer = new byte[AdminBroadcastFrame.MAX_RECORD_BYTES];
        int length = AdminBroadcastFrame.encode(buffer, (byte) type.wireValue(), 9L, WALL_NANOS, principal,
                List.of("RISK", "VENUE_OPERATOR"), reason, entries);
        return AdminBroadcastFrame.decode(buffer, 0, length);
    }

    private static Entry number(final String name, final long value) {
        return new Entry(name, TypeTag.LONG, AdminBroadcastFrame.encodeLong(value));
    }

    private static Entry string(final String name, final String value) {
        return new Entry(name, TypeTag.STRING, AdminBroadcastFrame.encodeString(value));
    }
}
