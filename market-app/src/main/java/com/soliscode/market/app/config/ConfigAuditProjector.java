/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

/// Feature 031 Phase 3 — async projector that tails the
/// `AdminBroadcastChannel` and writes each record into the
/// `market_config_audit` SQL table.
///
/// The broadcast log is the authoritative audit source; this table is a
/// projection maintained for fast SQL queries. Projection is best-effort
/// and independent of the overlay tailer — if the projector falls behind
/// or crashes, it resumes on restart (Chronicle tailer position managed
/// by the queue). The overlay remains correct regardless.
///
/// Runs in its own daemon thread. Only enabled when
/// `market.config.source=JDBC` in the primary process. Insert failures
/// are logged and the offending record is skipped; the tailer advances
/// so a persistently bad record never blocks the projector.
///
/// Thread safety: owns its tailer. Callers must not share the channel
/// with another consumer.
public final class ConfigAuditProjector {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigAuditProjector.class);

    private static final String INSERT_SQL =
            "INSERT INTO market_config_audit ("
                    + "correlation_id, command_type, key_name, type_tag, "
                    + "value_text, principal_name, principal_roles, "
                    + "reason, wall_clock_nanos) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final AdminBroadcastChannel channel;
    private final DataSource dataSource;
    private final String threadName;
    private final long parkNanosOnIdle;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private @Nullable Thread thread;

    /// Creates a projector wired to the given channel + datasource.
    ///
    /// @param channelArg          the broadcast channel to tail
    /// @param dataSourceArg       the JDBC DataSource (writes
    ///                         `market_config_audit`)
    /// @param threadNameArg       daemon thread name
    /// @param parkNanosOnIdleArg  park-between-polls duration
    public ConfigAuditProjector(final AdminBroadcastChannel channelArg,
                                final DataSource dataSourceArg,
                                final String threadNameArg,
                                final long parkNanosOnIdleArg) {
        if (channelArg == null) {
            throw new IllegalArgumentException("channel is required");
        }
        if (dataSourceArg == null) {
            throw new IllegalArgumentException("dataSource is required");
        }
        this.channel = channelArg;
        this.dataSource = dataSourceArg;
        this.threadName = threadNameArg != null ? threadNameArg : "config-audit-projector";
        this.parkNanosOnIdle = Math.max(parkNanosOnIdleArg, 1_000L);
    }

    /// Starts the daemon thread. Idempotent.
    public synchronized void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        thread = new Thread(this::loop, threadName);
        thread.setDaemon(true);
        thread.start();
        LOG.info("config.audit.projector.start thread={}", threadName);
    }

    /// Stops the daemon. Waits up to 2 seconds for graceful termination.
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(2_000);
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        LOG.info("config.audit.projector.stop thread={}", threadName);
    }

    /// Drains any records currently on the channel and projects each to
    /// the audit table. Intended for tests that want deterministic
    /// projection without a running daemon.
    ///
    /// @return number of broadcast records drained (not entry count)
    public int drainNow() {
        int drained = 0;
        while (channel.poll(this::project)) {
            drained++;
        }
        return drained;
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    private void loop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            boolean advanced = false;
            try {
                advanced = channel.poll(this::project);
            } catch (final Throwable t) {
                LOG.error("config.audit.projector.error thread={}", threadName, t);
            }
            if (!advanced) {
                LockSupport.parkNanos(parkNanosOnIdle);
            }
        }
    }

    private void project(final AdminBroadcastFrame.Decoded record) {
        String rolesJoined = record.principalRoles() != null
                ? String.join(",", record.principalRoles())
                : "";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
            for (final AdminBroadcastFrame.Entry entry : record.entries()) {
                ps.setLong(1, record.correlationId());
                ps.setShort(2, (short) (record.commandType() & 0xFF));
                ps.setString(3, entry.keyName());
                ps.setShort(4, (short) (entry.typeTag() & 0xFF));
                ps.setString(5, describeValue(entry));
                ps.setString(6, record.principalName());
                ps.setString(7, rolesJoined);
                ps.setString(8, record.reason());
                ps.setLong(9, record.wallClockNanos());
                ps.executeUpdate();
            }
        } catch (final SQLException ex) {
            LOG.error("config.audit.projector.insert-failed corr={} key-count={}",
                    record.correlationId(), record.entries().size(), ex);
        }
    }

    static @Nullable String describeValue(final AdminBroadcastFrame.Entry entry) {
        if (entry.isAbsent()) {
            return null;
        }
        byte tag = entry.typeTag();
        if (tag == AdminBroadcastFrame.TypeTag.LONG) {
            return Long.toString(entry.asLong());
        }
        if (tag == AdminBroadcastFrame.TypeTag.INTEGER) {
            return Integer.toString(entry.asInteger());
        }
        if (tag == AdminBroadcastFrame.TypeTag.BOOLEAN) {
            return Boolean.toString(entry.asBoolean());
        }
        if (tag == AdminBroadcastFrame.TypeTag.STRING
                || tag == AdminBroadcastFrame.TypeTag.ENUM) {
            return entry.asString();
        }
        return "<unknown-tag:" + tag + ">";
    }
}
