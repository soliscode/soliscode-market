package com.soliscode.market.app.instrument;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;

/// Feature 033 Phase E — dual-writes every successful `InstrumentGroupService`
/// mutation to `market_instrument_groups`.
///
/// Mirrors `MembershipJdbcDualWriter`: registered as a listener on the three
/// group lifecycle events (created / updated / deleted); each event triggers
/// an async MERGE / DELETE on a single-threaded executor. Failures are logged;
/// the admin broadcast log remains authoritative.
///
/// Only active when the Spring context opts into JDBC-backed persistence
/// (`market.config.source=JDBC`). Replay-originated events (relay tailer
/// applying records on a peer process) are filtered by `Principal.origin()
/// .startsWith("replay:")` so secondary processes sharing a JDBC source
/// don't double-write.
public final class InstrumentGroupJdbcDualWriter implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(
            InstrumentGroupJdbcDualWriter.class);

    private static final String GROUP_UPSERT_SQL =
            "MERGE INTO market_instrument_groups ("
                    + "group_id, name, trading_schedule_json, rfq_quote_window_seconds, "
                    + "rfq_dealers_csv, price_band_json, "
                    + "risk_max_order_notional, risk_max_daily_notional, risk_max_order_rate, "
                    + "session_type_eligibility_csv, "
                    + "created_at_nanos, updated_at_nanos) "
                    + "KEY(group_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String GROUP_DELETE_SQL =
            "DELETE FROM market_instrument_groups WHERE group_id = ?";

    private final DataSource dataSource;
    private final Executor executor;
    private final boolean ownsExecutor;

    /// Creates a dual-writer with the default single-daemon-thread executor.
    ///
    /// @param dataSourceArg the JDBC `DataSource`
    public InstrumentGroupJdbcDualWriter(final DataSource dataSourceArg) {
        this(dataSourceArg, defaultExecutor(), true);
    }

    /// Creates a dual-writer with a caller-supplied executor (tests pass
    /// `Runnable::run` for synchronous behaviour).
    ///
    /// @param dataSourceArg   the JDBC `DataSource`
    /// @param executorArg     the executor to dispatch writes on
    /// @param ownsExecutorArg true if `close()` should shut it down
    public InstrumentGroupJdbcDualWriter(final DataSource dataSourceArg,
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

    /// Registers this writer's lifecycle listeners with the given service.
    /// Idempotent — registering twice doubles the writes per mutation, so
    /// callers should invoke exactly once at bean init.
    ///
    /// @param service the group service to register with
    public void register(final InstrumentGroupService service) {
        service.onGroupCreated((g, by, src) -> onGroupCreatedOrUpdated(g, by));
        service.onGroupUpdated((prev, curr, by, src) -> onGroupCreatedOrUpdated(curr, by));
        service.onGroupDeleted((g, by, src) -> onGroupDeleted(g, by));
        log.info("instrument-group.jdbc.dual-writer.registered");
    }

    @Override
    public void close() {
        if (ownsExecutor && executor instanceof ExecutorService es) {
            es.shutdown();
        }
    }

    // ------------------------------------------------------------------
    // Listener bodies
    // ------------------------------------------------------------------

    private void onGroupCreatedOrUpdated(final InstrumentGroup group, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeGroup(group));
    }

    private void onGroupDeleted(final InstrumentGroup group, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> deleteGroup(group.groupId()));
    }

    private static boolean isReplay(final Principal by) {
        if (by == null || by.origin() == null) {
            return false;
        }
        return by.origin().startsWith("replay:");
    }

    // ------------------------------------------------------------------
    // SQL writers
    // ------------------------------------------------------------------

    private void writeGroup(final InstrumentGroup group) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(GROUP_UPSERT_SQL)) {
            ps.setString(1, group.groupId());
            ps.setString(2, group.name());
            setNullableString(ps, 3, group.tradingScheduleJson());
            setNullableLong(ps, 4, durationSecondsOrNull(group.rfqQuoteWindow()));
            ps.setString(5, serializeStringSet(group.rfqDealers()));
            setNullableString(ps, 6, group.priceBandJson());
            RiskLimitsConfig risk = group.riskLimits();
            setNullableLong(ps, 7, risk != null ? risk.maxOrderNotional() : null);
            setNullableLong(ps, 8, risk != null ? risk.maxDailyNotional() : null);
            setNullableInt(ps,  9, risk != null ? risk.maxOrderRate()     : null);
            ps.setString(10, serializeTradingModes(group.sessionTypeEligibility()));
            ps.setLong(11, group.createdAtNanos());
            ps.setLong(12, group.updatedAtNanos());
            ps.executeUpdate();
        } catch (SQLException ex) {
            log.error("instrument-group.jdbc.dual-writer.upsert-failed groupId={}",
                    group.groupId(), ex);
        }
    }

    private void deleteGroup(final String groupId) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(GROUP_DELETE_SQL)) {
            ps.setString(1, groupId);
            ps.executeUpdate();
        } catch (SQLException ex) {
            log.error("instrument-group.jdbc.dual-writer.delete-failed groupId={}",
                    groupId, ex);
        }
    }

    // ------------------------------------------------------------------
    // Type helpers
    // ------------------------------------------------------------------

    private static @Nullable Long durationSecondsOrNull(final @Nullable Duration d) {
        return d != null ? d.toSeconds() : null;
    }

    private static String serializeStringSet(final @Nullable Set<String> set) {
        if (set == null || set.isEmpty()) {
            return "";
        }
        return set.stream().sorted().collect(Collectors.joining(","));
    }

    private static String serializeTradingModes(final @Nullable Set<TradingMode> set) {
        if (set == null || set.isEmpty()) {
            return "";
        }
        return set.stream().map(Enum::name).sorted().collect(Collectors.joining(","));
    }

    private static void setNullableString(final PreparedStatement ps, final int i, final @Nullable String v)
            throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.CLOB);
        } else {
            ps.setString(i, v);
        }
    }

    private static void setNullableLong(final PreparedStatement ps, final int i, final @Nullable Long v)
            throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.BIGINT);
        } else {
            ps.setLong(i, v);
        }
    }

    private static void setNullableInt(final PreparedStatement ps, final int i, final @Nullable Integer v)
            throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.INTEGER);
        } else {
            ps.setInt(i, v);
        }
    }

    private static Executor defaultExecutor() {
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "instrument-group-jdbc-dual-writer");
            t.setDaemon(true);
            return t;
        };
        return Executors.newSingleThreadExecutor(tf);
    }
}
