/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigKeyRegistrar;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.Validator;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 031 Phase 3 — unit coverage for `ConfigJdbcDualWriter`.
/// Uses an in-memory H2 database to verify that typed-key mutations
/// surface as rows in the `market_config_properties` table.
@Tag("unit")
class ConfigJdbcDualWriterTest {

    private static final ConfigKey<Long> KEY = new ConfigKey<>(
            "test.risk.max-order-notional",
            Long.class,
            1_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            ConfigRole.VENUE_OPERATOR,
            Validator.alwaysValid());

    private JdbcDataSource ds;
    private @Nullable ConfigJdbcDualWriter writer;

    @BeforeEach
    void setUp() throws Exception {
        ds = new JdbcDataSource();
        ds.setUrl("jdbc:h2:mem:dualwriter-" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;NON_KEYWORDS=KEY,VALUE");
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE market_config_properties ("
                    + "key VARCHAR(255) PRIMARY KEY, "
                    + "value VARCHAR(1000) NOT NULL)");
        }
    }

    @AfterEach
    void tearDown() {
        if (writer != null) {
            writer.close();
        }
    }

    @Test
    @DisplayName("set through service propagates to jdbc")
    void setThroughServicePropagatesToJdbc() throws Exception {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        ConfigKeyCatalog catalog = new SingletonCatalog(KEY);
        // Synchronous executor so the test doesn't need to poll.
        Executor sync = Runnable::run;
        writer = new ConfigJdbcDualWriter(
                ds, sync, /*ownsExecutor=*/false);
        writer.register(svc, catalog);

        svc.set(KEY, 5_000_000L,
                new Principal("alice", Set.of("VENUE_OPERATOR"), "test"),
                "bump").get();

        assertThat(readValue(ds, KEY.name())).isEqualTo("5000000");
    }

    @Test
    @DisplayName("multiple sets upsert single row")
    void multipleSetsUpsertSingleRow() throws Exception {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        writer = new ConfigJdbcDualWriter(
                ds, Runnable::run, false);
        writer.register(svc, new SingletonCatalog(KEY));

        Principal p = new Principal("alice", Set.of("VENUE_OPERATOR"), "t");
        svc.set(KEY, 1L, p, "first").get();
        svc.set(KEY, 2L, p, "second").get();
        svc.set(KEY, 3L, p, "third").get();

        assertThat(readValue(ds, KEY.name())).isEqualTo("3");
        assertThat(rowCount(ds)).isEqualTo(1);
    }

    @Test
    @DisplayName("replay source is skipped")
    void replaySourceIsSkipped() throws Exception {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        AtomicInteger executorCalls = new AtomicInteger();
        Executor counting = r -> { executorCalls.incrementAndGet(); r.run(); };
        writer = new ConfigJdbcDualWriter(
                ds, counting, false);
        writer.register(svc, new SingletonCatalog(KEY));

        // applyReplayed fires listeners with ChangeSource.REPLAY.
        svc.applyReplayed(KEY, 7L);

        assertThat(executorCalls.get()).isZero();
        assertThat(rowCount(ds)).isZero();
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static @Nullable String readValue(final DataSource ds, final String key) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT value FROM market_config_properties WHERE key='"
                             + key + "'")) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static int rowCount(final DataSource ds) throws Exception {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM market_config_properties")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private record SingletonCatalog(ConfigKey<?> key) implements ConfigKeyCatalog {
        @Override
        public java.util.Optional<ConfigKey<?>> find(final String name) {
            return name.equals(key.name())
                    ? java.util.Optional.of(key) : java.util.Optional.empty();
        }

        @Override
        public java.util.Collection<ConfigKey<?>> all() {
            return java.util.List.of(key);
        }

        @SuppressWarnings("unused")
        private @Nullable SystemConfigService unused() {
            return null;
        }

        @SuppressWarnings("unused")
        private @Nullable ConfigKeyRegistrar unusedRegistrar() {
            return null;
        }
    }
}
