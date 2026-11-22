/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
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
import com.soliscode.market.app.config.JdbcUpsert;
import com.soliscode.market.app.config.JdbcUpsert.Value;

/// Feature 033 Phase E — dual-writes every successful `InstrumentGroupService`
/// mutation to `market_instrument_groups`.
///
/// Mirrors `MembershipJdbcDualWriter`: registered as a listener on the three
/// group lifecycle events (created / updated / deleted); each event triggers
/// an async upsert ([JdbcUpsert]) / DELETE on a single-threaded executor. Failures are logged;
/// the admin broadcast log remains authoritative.
///
/// Only active when the Spring context opts into JDBC-backed persistence
/// (`market.config.source=JDBC`). Replay-originated events (relay tailer
/// applying records on a peer process) are filtered by `Principal.origin()
/// .startsWith("replay:")` so secondary processes sharing a JDBC source
/// don't double-write.
public final class InstrumentGroupJdbcDualWriter implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(
            InstrumentGroupJdbcDualWriter.class);

    /// T-0296: a portable upsert (H2 and PostgreSQL); see [JdbcUpsert].
    private static final JdbcUpsert GROUPS = JdbcUpsert.table("market_instrument_groups", List.of("group_id"),
            List.of("group_id", "name", "trading_schedule_json", "rfq_quote_window_seconds", "rfq_dealers_csv",
                    "price_band_json", "risk_max_order_notional", "risk_max_daily_notional",
                    "risk_max_order_rate", "session_type_eligibility_csv", "created_at_nanos",
                    "updated_at_nanos", "rfq_dealers_per_request_min", "rfq_dealers_per_request_max",
                    "rfq_anonymization_strategy", "rfq_anonymization_min_dealers", "rfq_dealer_feedback",
                    "rfq_show_size_to_dealers", "rfq_min_quote_size", "rfq_quote_life"));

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
        LOG.info("instrument-group.jdbc.dual-writer.registered");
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
        RiskLimitsConfig risk = group.riskLimits();
        try (Connection conn = dataSource.getConnection()) {
            GROUPS.write(conn, List.of(Value.text(group.groupId()), Value.text(group.name()),
                    Value.text(group.tradingScheduleJson()),
                    Value.bigint(durationSecondsOrNull(group.rfqQuoteWindow())),
                    Value.text(serializeStringSet(group.rfqDealers())), Value.text(group.priceBandJson()),
                    Value.bigint(risk != null ? risk.maxOrderNotional() : null),
                    Value.bigint(risk != null ? risk.maxDailyNotional() : null),
                    Value.integer(risk != null ? risk.maxOrderRate() : null),
                    Value.text(serializeTradingModes(group.sessionTypeEligibility())),
                    Value.bigint(group.createdAtNanos()), Value.bigint(group.updatedAtNanos()),
                    // T-0311 (V13): the RFQ dealers-per-request bounds.
                    Value.integer(group.rfqDealersPerRequestMin()),
                    Value.integer(group.rfqDealersPerRequestMax()),
                    // T-0313 (V17): the RFQ disclosure model and anonymous minimum.
                    Value.text(group.rfqDisclosure() != null ? group.rfqDisclosure().name() : null),
                    Value.integer(group.rfqAnonymousMinDealers()),
                    // T-0314 (V18): the RFQ dealer-feedback level.
                    Value.text(group.rfqDealerFeedback() != null ? group.rfqDealerFeedback().name() : null),
                    // T-0312 (V19): whether the group's RFQ invitations carry the size.
                    Value.flag(group.rfqShowSizeToDealers()),
                    // T-0358 (V20): the minimum quote size of the group's RFQs.
                    Value.bigint(group.rfqMinQuoteSize()),
                    // T-0361 (V21): the quote life of the group's RFQs.
                    Value.text(group.rfqQuoteLife() != null ? group.rfqQuoteLife().name() : null)));
        } catch (final SQLException ex) {
            LOG.error("instrument-group.jdbc.dual-writer.upsert-failed groupId={}",
                    group.groupId(), ex);
        }
    }

    private void deleteGroup(final String groupId) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(GROUP_DELETE_SQL)) {
            ps.setString(1, groupId);
            ps.executeUpdate();
        } catch (final SQLException ex) {
            LOG.error("instrument-group.jdbc.dual-writer.delete-failed groupId={}",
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

    private static Executor defaultExecutor() {
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "instrument-group-jdbc-dual-writer");
            t.setDaemon(true);
            return t;
        };
        return Executors.newSingleThreadExecutor(tf);
    }
}
