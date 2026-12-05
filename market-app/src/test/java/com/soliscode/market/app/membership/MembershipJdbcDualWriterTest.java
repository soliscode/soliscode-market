/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.membership;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.NewAccountRequest;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 031 Phase 3b.2-deferred — unit coverage for
/// `MembershipJdbcDualWriter`. Uses an in-memory H2 database to verify
/// that firm + account mutations project into `market_firms` and
/// `market_accounts` tables.
@Tag("unit")
class MembershipJdbcDualWriterTest {

    private JdbcDataSource ds;
    private @Nullable MembershipJdbcDualWriter writer;

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setUrl("jdbc:h2:mem:memdualwriter-" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE market_firms (
                        firm_id           INT PRIMARY KEY,
                        name              VARCHAR(128) NOT NULL,
                        smp_enabled       BOOLEAN      NOT NULL,
                        suspended         BOOLEAN      NOT NULL,
                        created_at_nanos  BIGINT       NOT NULL,
                        updated_at_nanos  BIGINT       NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE market_accounts (
                        account_id              INT PRIMARY KEY,
                        firm_id                 INT          NOT NULL,
                        name                    VARCHAR(128) NOT NULL,
                        closed                  BOOLEAN      NOT NULL,
                        max_order_notional      BIGINT       NOT NULL DEFAULT 0,
                        max_open_exposure       BIGINT       NOT NULL DEFAULT 0,
                        max_net_long_position   BIGINT       NOT NULL DEFAULT 0,
                        max_net_short_position  BIGINT       NOT NULL DEFAULT 0,
                        max_gross_position      BIGINT       NOT NULL DEFAULT 0,
                        max_daily_qty           BIGINT       NOT NULL DEFAULT 0,
                        max_daily_notional      BIGINT       NOT NULL DEFAULT 0,
                        created_at_nanos        BIGINT       NOT NULL,
                        updated_at_nanos        BIGINT       NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE market_sessions (
                        sender_comp_id         VARCHAR(64)   NOT NULL,
                        target_comp_id         VARCHAR(64)   NOT NULL,
                        firm_id                INT           NOT NULL,
                        session_type           VARCHAR(32)   NOT NULL,
                        allowed_instrument_ids VARCHAR(1024) NOT NULL DEFAULT '',
                        cancel_on_disconnect   BOOLEAN       NOT NULL,
                        removed                BOOLEAN       NOT NULL DEFAULT FALSE,
                        created_at_nanos       BIGINT        NOT NULL,
                        updated_at_nanos       BIGINT        NOT NULL,
                        rfq_role               VARCHAR(16)   DEFAULT 'BOTH' NOT NULL,
                        rfq_cancel_on_disconnect BOOLEAN     DEFAULT TRUE NOT NULL,
                        protocol               VARCHAR(8)  DEFAULT 'FIX' NOT NULL,
                        gateway                INTEGER     DEFAULT 1 NOT NULL,
                        PRIMARY KEY (sender_comp_id, target_comp_id)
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
    @DisplayName("create firm propagates to jdbc")
    void createFirmPropagatesToJdbc() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        writer = new MembershipJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        Principal admin = new Principal(
                "alice", Set.of("VENUE_OPERATOR"), "rest:test");
        svc.createFirm(new NewFirmRequest(1, "Alpha Corp", true), admin, "onboard").get();

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT name, smp_enabled, suspended FROM market_firms WHERE firm_id = 1")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("name")).isEqualTo("Alpha Corp");
            assertThat(rs.getBoolean("smp_enabled")).isTrue();
            assertThat(rs.getBoolean("suspended")).isFalse();
        }
    }

    @Test
    @DisplayName("suspend and resume firm update jdbc row")
    void suspendAndResumeFirmUpdateJdbcRow() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        writer = new MembershipJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        Principal venue = new Principal(
                "alice", Set.of("VENUE_OPERATOR"), "rest:test");
        Principal risk = new Principal(
                "r", Set.of("RISK_ADMIN"), "rest:risk");
        svc.createFirm(new NewFirmRequest(2, "Bravo", false), venue, "onboard").get();

        svc.suspendFirm(2, risk, "compliance").get();
        assertThat(readFirmSuspended(2)).isTrue();

        svc.resumeFirm(2, risk, "resolved").get();
        assertThat(readFirmSuspended(2)).isFalse();
    }

    @Test
    @DisplayName("create account propagates with risk fields")
    void createAccountPropagatesWithRiskFields() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        writer = new MembershipJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        Principal venue = new Principal(
                "alice", Set.of("VENUE_OPERATOR"), "rest:test");
        svc.createFirm(new NewFirmRequest(3, "Charlie", false), venue, "setup").get();
        svc.createAccount(new NewAccountRequest(
                10, 3, "BOOK-C", 5_000_000L, 0, 0, 0, 0, 0, 0),
                venue, "onboard").get();

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT firm_id, name, closed, max_order_notional "
                             + "FROM market_accounts WHERE account_id = 10")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("firm_id")).isEqualTo(3);
            assertThat(rs.getString("name")).isEqualTo("BOOK-C");
            assertThat(rs.getBoolean("closed")).isFalse();
            assertThat(rs.getLong("max_order_notional")).isEqualTo(5_000_000L);
        }
    }

    @Test
    @DisplayName("replay originated apply is skipped")
    void replayOriginatedApplyIsSkipped() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        AtomicInteger executorCalls = new AtomicInteger();
        Executor counting = r -> { executorCalls.incrementAndGet(); r.run(); };
        writer = new MembershipJdbcDualWriter(ds, counting, false);
        writer.register(svc);

        // Origin starts with "replay:" — simulates relay-side tailer.
        Principal replayActor = new Principal(
                "replay", Set.of(), "replay:membership");
        svc.applyFirmCreated(
                new Firm(99, "ReplayFirm", false, false, 0L, 0L), replayActor);

        assertThat(executorCalls.get())
                .as("replay-origin events should skip JDBC write-through")
                .isZero();
    }

    @Test
    @DisplayName("add session propagates to jdbc")
    void addSessionPropagatesToJdbc() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        writer = new MembershipJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        Principal venue = new Principal("alice", Set.of("VENUE_OPERATOR"), "rest:test");
        svc.createFirm(new NewFirmRequest(10, "Delta", false), venue, "setup").get();
        svc.addSession(new NewSessionRequest(
                "CLIENT-1", "MARKET", 10, SessionType.ORDER_ENTRY, Set.of(), false),
                venue, "phase4.4").get();

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT firm_id, session_type, allowed_instrument_ids, "
                             + "cancel_on_disconnect, removed "
                             + "FROM market_sessions "
                             + "WHERE sender_comp_id='MARKET' AND target_comp_id='CLIENT-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("firm_id")).isEqualTo(10);
            assertThat(rs.getString("session_type")).isEqualTo("ORDER_ENTRY");
            assertThat(rs.getString("allowed_instrument_ids")).isEqualTo("");
            assertThat(rs.getBoolean("cancel_on_disconnect")).isFalse();
            assertThat(rs.getBoolean("removed")).isFalse();
        }
    }

    @Test
    @DisplayName("remove session sets removed flag")
    void removeSessionSetsRemovedFlag() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        writer = new MembershipJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        Principal venue = new Principal("alice", Set.of("VENUE_OPERATOR"), "rest:test");
        svc.createFirm(new NewFirmRequest(11, "Echo", false), venue, "setup").get();
        svc.addSession(new NewSessionRequest(
                "REM-1", "MARKET", 11, SessionType.ORDER_ENTRY, Set.of(), false),
                venue, "phase4.4").get();
        svc.removeSession("MARKET", "REM-1", venue, "phase4.4 test").get();

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT removed FROM market_sessions "
                             + "WHERE sender_comp_id='MARKET' AND target_comp_id='REM-1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean("removed")).isTrue();
        }
    }

    @Test
    @DisplayName("add session with instrument ids serializes comma separated")
    void addSessionWithInstrumentIdsSerializesCommaSeparated() throws Exception {
        InMemoryMembershipService svc = new InMemoryMembershipService();
        writer = new MembershipJdbcDualWriter(ds, Runnable::run, false);
        writer.register(svc);

        Principal venue = new Principal("alice", Set.of("VENUE_OPERATOR"), "rest:test");
        svc.createFirm(new NewFirmRequest(12, "Foxtrot", false), venue, "setup").get();
        svc.addSession(new NewSessionRequest(
                "CLIENT-INSTR", "MARKET", 12, SessionType.ORDER_ENTRY,
                Set.of(3, 1, 2), false),
                venue, "phase4.4").get();

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT allowed_instrument_ids FROM market_sessions "
                             + "WHERE sender_comp_id='MARKET' AND target_comp_id='CLIENT-INSTR'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("allowed_instrument_ids")).isEqualTo("1,2,3");
        }
    }

    private boolean readFirmSuspended(final int firmId) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT suspended FROM market_firms WHERE firm_id = " + firmId)) {
            if (!rs.next()) {
                throw new AssertionError("firm " + firmId + " not in JDBC");
            }
            return rs.getBoolean(1);
        }
    }
}
