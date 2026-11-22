/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.ConfigChangeListener;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.app.config.JdbcUpsert.Value;

/// Feature 031 Phase 3 — dual-writes every typed-config mutation to the
/// `market_config_properties` SQL table.
///
/// Registered as a `ConfigChangeListener` on every key in the catalog;
/// each successful REST-sourced mutation triggers an asynchronous upsert
/// ([JdbcUpsert]) via a single-threaded executor. Failure is logged; the broadcast log
/// remains the authoritative source.
///
/// Log-first contract (per ADR 015): the sequencer/broadcast append is
/// the durable step. JDBC is lag-tolerant — external tools querying the
/// table see slightly stale values briefly; live processes see the
/// change immediately via the broadcast overlay.
///
/// Only active on the PRIMARY process when `market.config.source=JDBC`.
/// REPLAY / STARTUP_BASELINE updates are ignored to prevent the relay
/// (when it shares a datasource) from double-writing.
public final class ConfigJdbcDualWriter implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigJdbcDualWriter.class);

    /// T-0296: a portable upsert (H2 and PostgreSQL); see [JdbcUpsert].
    private static final JdbcUpsert PROPERTIES = JdbcUpsert.table("market_config_properties", List.of("key"),
            List.of("key", "value"));

    private final DataSource dataSource;
    private final Executor executor;
    private final boolean ownsExecutor;

    /// Creates a dual-writer with the default single-daemon-thread executor.
    ///
    /// @param dataSourceArg the JDBC DataSource for writes
    public ConfigJdbcDualWriter(final DataSource dataSourceArg) {
        this(dataSourceArg, defaultExecutor(), true);
    }

    /// Creates a dual-writer with a caller-supplied executor (tests).
    ///
    /// @param dataSourceArg     the JDBC DataSource
    /// @param executorArg       the executor to dispatch writes on
    /// @param ownsExecutorArg   true if `close()` should shut it down
    public ConfigJdbcDualWriter(final DataSource dataSourceArg,
                                final Executor executorArg,
                                final boolean ownsExecutorArg) {
        if (dataSourceArg == null) {
            throw new IllegalArgumentException("dataSource is required");
        }
        if (executorArg == null) {
            throw new IllegalArgumentException("executor is required");
        }
        this.dataSource = dataSourceArg;
        this.executor = executorArg;
        this.ownsExecutor = ownsExecutorArg;
    }

    /// Registers this dual-writer as a `ConfigChangeListener` for every
    /// key in the catalog. Idempotent — registering twice doubles
    /// the writes per mutation, so callers should invoke exactly once at
    /// bean init.
    ///
    /// @param service the system config service to register with
    /// @param catalog the catalog of typed keys
    public void register(final SystemConfigService service, final ConfigKeyCatalog catalog) {
        Collection<ConfigKey<?>> keys = catalog.all();
        for (final ConfigKey<?> key : keys) {
            registerOne(service, key);
        }
        LOG.info("config.jdbc.dual-writer.registered keys={}", keys.size());
    }

    @Override
    public void close() {
        if (ownsExecutor && executor instanceof ExecutorService es) {
            es.shutdown();
        }
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private <T> void registerOne(final SystemConfigService service, final ConfigKey<?> key) {
        ConfigKey<T> typed = (ConfigKey<T>) key;
        ConfigChangeListener<T> listener = (k, oldV, newV, src) -> {
            if (src != ChangeSource.REST && src != ChangeSource.FIX_ADMIN) {
                return;
            }
            String keyName = k.name();
            String valueText = newV == null ? null : newV.toString();
            executor.execute(() -> writeThrough(keyName, valueText));
        };
        service.onChange(typed, listener);
    }

    private void writeThrough(final String key, final @Nullable String value) {
        try (Connection conn = dataSource.getConnection()) {
            PROPERTIES.write(conn, List.of(Value.text(key), Value.text(value == null ? "" : value)));
        } catch (final SQLException ex) {
            LOG.error("config.jdbc.dual-writer.failed key={} value={}",
                    key, value, ex);
        }
    }

    private static Executor defaultExecutor() {
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "config-jdbc-dual-writer");
            t.setDaemon(true);
            return t;
        };
        return Executors.newSingleThreadExecutor(tf);
    }
}
