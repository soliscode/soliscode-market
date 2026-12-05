/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.membership;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.Session;
import com.soliscode.market.app.config.JdbcUpsert;
import com.soliscode.market.app.config.JdbcUpsert.Value;

/// Feature 031 Phase 3b.2-deferred — dual-writes every successful
/// `MembershipService` mutation to `market_firms` / `market_accounts`.
///
/// Registered as a listener on every lifecycle event (firm
/// created/updated/suspended/resumed; account created/updated/closed); each
/// event triggers an async upsert ([JdbcUpsert]) on a single-threaded executor.
/// Failures are logged; the broadcast log remains authoritative.
///
/// Only active when the Spring context opts into JDBC-backed persistence
/// (`market.config.source=JDBC`). Replay-originated events (tailer apply
/// on relay processes) are filtered out so secondary processes sharing a
/// JDBC source don't double-write.
public final class MembershipJdbcDualWriter implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(
            MembershipJdbcDualWriter.class);

    /// T-0296: portable upserts (H2 and PostgreSQL); see [JdbcUpsert].
    private static final JdbcUpsert FIRMS = JdbcUpsert.table("market_firms", List.of("firm_id"),
            List.of("firm_id", "name", "smp_enabled", "suspended", "created_at_nanos", "updated_at_nanos"));

    private static final JdbcUpsert ACCOUNTS = JdbcUpsert.table("market_accounts", List.of("account_id"),
            List.of("account_id", "firm_id", "name", "closed", "max_order_notional", "max_open_exposure",
                    "max_net_long_position", "max_net_short_position", "max_gross_position", "max_daily_qty",
                    "max_daily_notional", "created_at_nanos", "updated_at_nanos"));

    private static final JdbcUpsert SESSIONS = JdbcUpsert.table("market_sessions",
            List.of("sender_comp_id", "target_comp_id"),
            List.of("sender_comp_id", "target_comp_id", "firm_id", "session_type", "allowed_instrument_ids",
                    "cancel_on_disconnect", "removed", "created_at_nanos", "updated_at_nanos", "rfq_role",
                    "rfq_cancel_on_disconnect", "protocol", "gateway"));

    private final DataSource dataSource;
    private final Executor executor;
    private final boolean ownsExecutor;

    /// Creates a dual-writer with the default single-daemon-thread executor.
    ///
    /// @param dataSourceArg the JDBC `DataSource`
    public MembershipJdbcDualWriter(final DataSource dataSourceArg) {
        this(dataSourceArg, defaultExecutor(), true);
    }

    /// Creates a dual-writer with a caller-supplied executor (tests pass
    /// `Runnable::run` for synchronous behaviour).
    ///
    /// @param dataSourceArg   the JDBC `DataSource`
    /// @param executorArg     the executor to dispatch writes on
    /// @param ownsExecutorArg true if `close()` should shut it down
    public MembershipJdbcDualWriter(final DataSource dataSourceArg,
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
    /// @param service the membership service to register with
    public void register(final MembershipService service) {
        service.onFirmCreated(this::onFirmCreated);
        service.onFirmUpdated((prev, curr, by) -> onFirmUpdated(curr, by));
        service.onFirmSuspended((firm, by, reason) -> onFirmSuspended(firm, by));
        service.onFirmResumed((firm, by, reason) -> onFirmResumed(firm, by));
        service.onAccountCreated(this::onAccountCreated);
        service.onAccountUpdated((prev, curr, by) -> onAccountUpdated(curr, by));
        service.onAccountClosed((account, by, reason) -> onAccountClosed(account, by));
        service.onSessionAdded(this::onSessionAdded);
        service.onSessionUpdated((prev, curr, by) -> onSessionUpdated(curr, by));
        service.onSessionRemoved((session, by, reason) -> onSessionRemoved(session, by));
        LOG.info("membership.jdbc.dual-writer.registered");
    }

    @Override
    public void close() {
        if (ownsExecutor && executor instanceof ExecutorService es) {
            es.shutdown();
        }
    }

    // ------------------------------------------------------------------
    // Listener bodies — each dispatches an async write-through, filtering
    // out records whose origin signals they came from the tailer.
    // ------------------------------------------------------------------

    private void onFirmCreated(final Firm firm, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeFirm(firm));
    }

    private void onFirmUpdated(final Firm current, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeFirm(current));
    }

    private void onFirmSuspended(final Firm firm, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeFirm(firm));
    }

    private void onFirmResumed(final Firm firm, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeFirm(firm));
    }

    private void onAccountCreated(final Account account, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeAccount(account));
    }

    private void onAccountUpdated(final Account current, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeAccount(current));
    }

    private void onAccountClosed(final Account account, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeAccount(account));
    }

    private void onSessionAdded(final Session session, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeSession(session));
    }

    private void onSessionUpdated(final Session current, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeSession(current));
    }

    private void onSessionRemoved(final Session session, final Principal by) {
        if (isReplay(by)) {
            return;
        }
        executor.execute(() -> writeSession(session));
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

    private void writeFirm(final Firm firm) {
        try (Connection conn = dataSource.getConnection()) {
            FIRMS.write(conn, List.of(Value.integer(firm.id()), Value.text(firm.name()),
                    Value.bool(firm.smpEnabled()), Value.bool(firm.suspended()),
                    Value.bigint(firm.createdAtNanos()), Value.bigint(firm.updatedAtNanos())));
        } catch (final SQLException ex) {
            LOG.error("membership.jdbc.dual-writer.firm-failed firmId={}",
                    firm.id(), ex);
        }
    }

    private void writeAccount(final Account account) {
        try (Connection conn = dataSource.getConnection()) {
            ACCOUNTS.write(conn, List.of(Value.integer(account.id()), Value.integer(account.firmId()),
                    Value.text(account.name()), Value.bool(account.closed()),
                    Value.bigint(account.maxOrderNotional()), Value.bigint(account.maxOpenExposure()),
                    Value.bigint(account.maxNetLongPosition()), Value.bigint(account.maxNetShortPosition()),
                    Value.bigint(account.maxGrossPosition()), Value.bigint(account.maxDailyQty()),
                    Value.bigint(account.maxDailyNotional()), Value.bigint(account.createdAtNanos()),
                    Value.bigint(account.updatedAtNanos())));
        } catch (final SQLException ex) {
            LOG.error("membership.jdbc.dual-writer.account-failed accountId={}",
                    account.id(), ex);
        }
    }

    private void writeSession(final Session session) {
        try (Connection conn = dataSource.getConnection()) {
            SESSIONS.write(conn, List.of(Value.text(session.senderCompId()), Value.text(session.targetCompId()),
                    Value.integer(session.firmId()), Value.text(session.sessionType().name()),
                    Value.text(serializeInstrumentIds(session.allowedInstrumentIds())),
                    Value.bool(session.cancelOnDisconnect()), Value.bool(session.removed()),
                    Value.bigint(session.createdAtNanos()), Value.bigint(session.updatedAtNanos()),
                    Value.text(session.rfqRole().name()), Value.bool(session.rfqCancelOnDisconnect()),
                    Value.text(session.protocol().name()), Value.integer(session.gateway())));
        } catch (final SQLException ex) {
            LOG.error("membership.jdbc.dual-writer.session-failed key={}",
                    session.senderCompId() + "/" + session.targetCompId(), ex);
        }
    }

    private static String serializeInstrumentIds(final Set<Integer> ids) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        return ids.stream().sorted().map(Object::toString).collect(Collectors.joining(","));
    }

    private static Executor defaultExecutor() {
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "membership-jdbc-dual-writer");
            t.setDaemon(true);
            return t;
        };
        return Executors.newSingleThreadExecutor(tf);
    }
}
