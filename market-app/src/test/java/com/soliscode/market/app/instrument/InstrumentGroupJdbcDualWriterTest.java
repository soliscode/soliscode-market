/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;

import org.h2.jdbcx.JdbcDataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 033 Phase E — unit coverage for `InstrumentGroupJdbcDualWriter`.
/// Uses an in-memory H2 database to verify that group lifecycle events
/// project correctly into `market_instrument_groups`.
@Tag("unit")
class InstrumentGroupJdbcDualWriterTest {

    private static final Principal OPERATOR =
            new Principal("op", Set.of("VENUE_OPERATOR"), "test");
    private static final Principal REPLAY_ACTOR =
            new Principal("replay", Set.of("VENUE_OPERATOR"), "replay:instrument-group");

    @SuppressWarnings("NullAway")
    private JdbcDataSource ds;
    private @Nullable InstrumentGroupJdbcDualWriter writer;

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setUrl("jdbc:h2:mem:groupwriter-" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE market_instrument_groups (
                        group_id                       VARCHAR(64)  PRIMARY KEY,
                        name                           VARCHAR(256) NOT NULL,
                        trading_schedule_json          CLOB             NULL,
                        rfq_quote_window_seconds       BIGINT           NULL,
                        rfq_dealers_csv                VARCHAR(2048) NOT NULL DEFAULT '',
                        price_band_json                CLOB             NULL,
                        risk_max_order_notional        BIGINT           NULL,
                        risk_max_daily_notional        BIGINT           NULL,
                        risk_max_order_rate            INT              NULL,
                        session_type_eligibility_csv   VARCHAR(256) NOT NULL DEFAULT '',
                        created_at_nanos               BIGINT       NOT NULL,
                        updated_at_nanos               BIGINT       NOT NULL,
                        rfq_dealers_per_request_min    INT              NULL,
                        rfq_dealers_per_request_max    INT              NULL,
                        rfq_anonymization_strategy     VARCHAR(32)      NULL,
                        rfq_anonymization_min_dealers  INT              NULL,
                        rfq_dealer_feedback            VARCHAR(32)      NULL,
                        rfq_show_size_to_dealers       BOOLEAN          NULL,
                        rfq_min_quote_size             BIGINT           NULL,
                        rfq_quote_life                 VARCHAR(32)      NULL
                    )""");
        }
    }

    @AfterEach
    void tearDown() {
        if (writer != null) {
            writer.close();
        }
    }

    @Test
    @DisplayName("create group writes row with all fields")
    void createGroupWritesRowWithAllFields() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest(
                "US_LC", "US Large Cap", null, Duration.ofSeconds(30),
                Set.of("D1", "D2"), null,
                new RiskLimitsConfig(1_000_000L, 50_000_000L, 100),
                Set.of(TradingMode.ORDER, TradingMode.RFQ)),
                OPERATOR, "create").get();

        Row row = Objects.requireNonNull(readRow("US_LC"));
        assertThat(row.name).isEqualTo("US Large Cap");
        assertThat(row.rfqWindowSeconds).isEqualTo(30L);
        assertThat(row.rfqDealersCsv).isEqualTo("D1,D2");
        assertThat(row.maxOrderNotional).isEqualTo(1_000_000L);
        assertThat(row.maxDailyNotional).isEqualTo(50_000_000L);
        assertThat(row.maxOrderRate).isEqualTo(100);
        assertThat(row.eligibilityCsv).isEqualTo("ORDER,RFQ");
    }

    @Test
    @DisplayName("update group overwrites row")
    void updateGroupOverwritesRow() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest(
                "G1", "G1", null, Duration.ofSeconds(30), null, null, null, null),
                OPERATOR, "create").get();
        svc.updateGroup("G1", new GroupUpdate(
                null, FieldOverride.keep(),
                FieldOverride.set(Duration.ofSeconds(60)),
                FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep()),
                OPERATOR, "bump").get();

        Row row = Objects.requireNonNull(readRow("G1"));
        assertThat(row.rfqWindowSeconds).isEqualTo(60L);
    }

    @Test
    void theDealersPerRequestBoundsAreWrittenAndCleared() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null, null,
                null, 2, 6), OPERATOR, "create").get();
        assertThat(readBounds("G1")).containsExactly(2, 6);
        svc.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.clear(), FieldOverride.set(7)), OPERATOR, "bounds").get();
        assertThat(readBounds("G1")).containsExactly(null, 7);
    }

    private @Nullable Integer[] readBounds(final String groupId) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT rfq_dealers_per_request_min, rfq_dealers_per_request_max "
                     + "FROM market_instrument_groups WHERE group_id = '" + groupId + "'")) {
            assertThat(rs.next()).isTrue();
            int min = rs.getInt(1);
            Integer minOrNull = rs.wasNull() ? null : min;
            int max = rs.getInt(2);
            Integer maxOrNull = rs.wasNull() ? null : max;
            return new @Nullable Integer[] {minOrNull, maxOrNull};
        }
    }

    @Test
    void theDisclosureModelAndAnonymousMinimumAreWrittenAndCleared() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null, null,
                null, null, null, RfqDisclosure.FULL_DISCLOSURE, 3), OPERATOR, "create").get();
        assertThat(readDisclosure("G1")).containsExactly("FULL_DISCLOSURE", 3);
        svc.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.clear(), FieldOverride.set(4)),
                OPERATOR, "model").get();
        assertThat(readDisclosure("G1")).containsExactly(null, 4);
    }

    /// T-0314 (V18): a group's dealer-feedback level is written, and cleared to NULL.
    @Test
    void theDealerFeedbackLevelIsWrittenAndCleared() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, RfqDealerFeedback.BEST), OPERATOR, "create").get();
        assertThat(readFeedback("G1")).isEqualTo("BEST");
        svc.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.clear()), OPERATOR, "feedback").get();
        assertThat(readFeedback("G1")).isNull();
    }

    /// T-0312 (V19): a group's size disclosure is written, and cleared to NULL.
    @Test
    void theSizeDisclosureIsWrittenAndCleared() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, Boolean.FALSE), OPERATOR, "create").get();
        assertThat(readShowSize("G1")).isFalse();
        svc.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.clear()), OPERATOR, "size").get();
        assertThat(readShowSize("G1")).isNull();
    }

    /// T-0358 (V20): a group's minimum quote size is written, and cleared to NULL.
    @Test
    void theMinimumQuoteSizeIsWrittenAndCleared() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, 500L), OPERATOR, "create").get();
        assertThat(readMinQuoteSize("G1")).isEqualTo(500L);
        svc.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.clear()), OPERATOR, "minimum").get();
        assertThat(readMinQuoteSize("G1")).isNull();
    }

    /// T-0361 (V21): a group's quote life is written, and cleared to NULL.
    @Test
    void theQuoteLifeIsWrittenAndCleared() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest("G1", "G1", null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, RfqQuoteLife.END_AT_CLOSE), OPERATOR, "create").get();
        assertThat(readQuoteLife("G1")).isEqualTo("END_AT_CLOSE");
        svc.updateGroup("G1", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.clear()), OPERATOR,
                "quote life").get();
        assertThat(readQuoteLife("G1")).isNull();
    }

    private @Nullable String readQuoteLife(final String groupId) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT rfq_quote_life FROM market_instrument_groups"
                     + " WHERE group_id = '" + groupId + "'")) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private @Nullable Long readMinQuoteSize(final String groupId) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT rfq_min_quote_size FROM market_instrument_groups"
                     + " WHERE group_id = '" + groupId + "'")) {
            assertThat(rs.next()).isTrue();
            long value = rs.getLong(1);
            return rs.wasNull() ? null : value;
        }
    }

    private @Nullable Boolean readShowSize(final String groupId) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT rfq_show_size_to_dealers FROM market_instrument_groups"
                     + " WHERE group_id = '" + groupId + "'")) {
            assertThat(rs.next()).isTrue();
            boolean value = rs.getBoolean(1);
            return rs.wasNull() ? null : value;
        }
    }

    private @Nullable String readFeedback(final String groupId) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT rfq_dealer_feedback FROM market_instrument_groups"
                     + " WHERE group_id = '" + groupId + "'")) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private @Nullable Object[] readDisclosure(final String groupId) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT rfq_anonymization_strategy, rfq_anonymization_min_dealers "
                     + "FROM market_instrument_groups WHERE group_id = '" + groupId + "'")) {
            assertThat(rs.next()).isTrue();
            String model = rs.getString(1);
            int min = rs.getInt(2);
            Integer minOrNull = rs.wasNull() ? null : min;
            return new @Nullable Object[] {model, minOrNull};
        }
    }

    @Test
    @DisplayName("delete group removes row")
    void deleteGroupRemovesRow() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest(
                "G1", "G1", null, null, null, null, null, null), OPERATOR, "create").get();
        assertThat(readRow("G1")).isNotNull();

        svc.deleteGroup("G1", OPERATOR, "remove").get();
        assertThat(readRow("G1")).isNull();
    }

    @Test
    @DisplayName("replay originated event is skipped")
    void replayOriginatedEventIsSkipped() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        // Simulate a relay applying a replayed CREATE record — listener fires
        // with REPLAY-origin principal; dual-writer must skip.
        InstrumentGroup g = new InstrumentGroup(
                "REPLAYED", "Replayed", null, null, null, null, null, null,
                100L, 100L);
        svc.applyGroupCreated(g, REPLAY_ACTOR, ChangeSource.REPLAY);

        assertThat(readRow("REPLAYED")).isNull();
    }

    @Test
    @DisplayName("nullable fields stored as null")
    void nullableFieldsStoredAsNull() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest(
                "MIN", "Minimal", null, null, null, null, null, null),
                OPERATOR, "create").get();

        Row row = Objects.requireNonNull(readRow("MIN"));
        assertThat(row.rfqWindowSeconds).isNull();
        assertThat(row.maxOrderNotional).isNull();
        assertThat(row.maxDailyNotional).isNull();
        assertThat(row.maxOrderRate).isNull();
        assertThat(row.rfqDealersCsv).isEmpty();
        assertThat(row.eligibilityCsv).isEmpty();
    }

    @Test
    @DisplayName("multiple updates idempotent merge")
    void multipleUpdatesIdempotentMerge() throws Exception {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();
        writer = new InstrumentGroupJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        svc.createGroup(new NewGroupRequest(
                "G1", "G1", null, Duration.ofSeconds(10), null, null, null, null),
                OPERATOR, "create").get();
        for (int s = 11; s <= 20; s++) {
            svc.updateGroup("G1", new GroupUpdate(
                    null, FieldOverride.keep(),
                    FieldOverride.set(Duration.ofSeconds(s)),
                    FieldOverride.keep(), FieldOverride.keep(),
                    FieldOverride.keep(), FieldOverride.keep()),
                    OPERATOR, "bump").get();
        }

        Row row = Objects.requireNonNull(readRow("G1"));
        assertThat(row.rfqWindowSeconds).isEqualTo(20L);
        // Confirm no duplicate rows
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM market_instrument_groups WHERE group_id = 'G1'")) {
            rs.next();
            assertThat(rs.getInt(1)).isEqualTo(1);
        }
    }

    private @Nullable Row readRow(final String groupId) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT name, rfq_quote_window_seconds, rfq_dealers_csv, "
                             + "risk_max_order_notional, risk_max_daily_notional, "
                             + "risk_max_order_rate, session_type_eligibility_csv "
                             + "FROM market_instrument_groups WHERE group_id = '"
                             + groupId + "'")) {
            if (!rs.next()) {
                return null;
            }
            Row row = new Row();
            row.name = rs.getString(1);
            long ws = rs.getLong(2);
            row.rfqWindowSeconds = rs.wasNull() ? null : ws;
            row.rfqDealersCsv = rs.getString(3);
            long mn = rs.getLong(4);
            row.maxOrderNotional = rs.wasNull() ? null : mn;
            long md = rs.getLong(5);
            row.maxDailyNotional = rs.wasNull() ? null : md;
            int mr = rs.getInt(6);
            row.maxOrderRate = rs.wasNull() ? null : mr;
            row.eligibilityCsv = rs.getString(7);
            return row;
        }
    }

    private static final class Row {
        @SuppressWarnings("NullAway")
        String name;
        @Nullable Long rfqWindowSeconds;
        @SuppressWarnings("NullAway")
        String rfqDealersCsv;
        @Nullable Long maxOrderNotional;
        @Nullable Long maxDailyNotional;
        @Nullable Integer maxOrderRate;
        @SuppressWarnings("NullAway")
        String eligibilityCsv;
    }
}
