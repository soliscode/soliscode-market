/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.instrument;

import java.sql.Connection;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.app.config.JdbcUpsert;
import com.soliscode.market.app.config.JdbcUpsert.Value;
import com.soliscode.market.refdata.InMemoryInstrumentService;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Feature 041 RD-8 (T-0294): with the JDBC config source, `market_instruments` stores each
/// instrument as the venue last had it, so that an instrument edited at runtime keeps its edit
/// after a restart.
///
/// - [#loadInto] runs at start-up, after the settings have seeded the instruments. An empty
///   table is filled from them. Otherwise each stored row replaces its instrument's
///   configuration (tick, limits, trading mode, price band, group, overrides, reference data),
///   applied as a runtime edit would be; halted and suspended are kept as they are, being trading
///   state. A stored instrument the settings do not define is loaded with a warning: matching and
///   market data are configured from the settings, so it cannot trade. An instrument the settings
///   define and the table does not hold is added to the table.
/// - [#register] writes every later create and update through, asynchronously on one thread,
///   as the other JDBC writers do. A failed write is logged; the venue keeps running.
///
/// The row holds the instrument in full as JSON (its broadcast form), which is what is read
/// back; the other columns repeat its fields for queries.
public final class InstrumentJdbcStore implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(InstrumentJdbcStore.class);

    private static final JdbcUpsert INSTRUMENTS = JdbcUpsert.table("market_instruments", List.of("id"),
            List.of("id", "symbol", "tick_size", "min_price", "max_price", "min_qty", "max_qty", "lot_size",
                    "pb_enabled", "pb_reference", "pb_width_bps", "max_order_size", "trading_mode",
                    "min_display_qty", "group_id", "security_type", "security_id", "security_id_source",
                    "coupon_rate", "maturity_date", "issue_date", "currency", "created_at_nanos",
                    "updated_at_nanos", "instrument_json"));

    private final DataSource dataSource;
    private final ObjectMapper mapper;
    private final Executor executor;
    private final boolean ownsExecutor;

    /// Creates a store writing on its own thread.
    ///
    /// @param dataSourceArg the database
    /// @param mapperArg     the JSON mapper (the broadcast's)
    public InstrumentJdbcStore(final DataSource dataSourceArg, final ObjectMapper mapperArg) {
        this(dataSourceArg, mapperArg, Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "instrument-jdbc-store");
            t.setDaemon(true);
            return t;
        }), true);
    }

    /// Creates a store writing on the given executor (tests pass `Runnable::run`).
    ///
    /// @param dataSourceArg   the database
    /// @param mapperArg       the JSON mapper
    /// @param executorArg     where writes run
    /// @param ownsExecutorArg whether [#close] shuts the executor down
    public InstrumentJdbcStore(final DataSource dataSourceArg, final ObjectMapper mapperArg,
            final Executor executorArg, final boolean ownsExecutorArg) {
        this.dataSource = dataSourceArg;
        this.mapper = mapperArg;
        this.executor = executorArg;
        this.ownsExecutor = ownsExecutorArg;
    }

    /// Applies the stored instruments over those the settings seeded, and stores the ones the
    /// table does not hold.
    ///
    /// @param overlay the instrument service, already seeded from the settings
    /// @throws IllegalStateException if the table cannot be read or a row cannot be parsed
    public void loadInto(final InMemoryInstrumentService overlay) {
        List<Instrument> stored = readAll();
        Set<Integer> storedIds = new HashSet<>();
        for (final Instrument row : stored) {
            storedIds.add(row.id());
            Optional<Instrument> seeded = overlay.findInstrument(row.id());
            if (seeded.isPresent()) {
                Instrument current = seeded.get();
                Instrument edited = withState(row, current.halted(), current.suspended());
                if (!edited.equals(current)) {
                    overlay.applyInstrumentUpdated(current, edited, Principal.SYSTEM);
                    LOG.info("Instrument {} (id {}): configuration loaded from the database", row.symbol(), row.id());
                }
            } else {
                overlay.applyInstrumentCreated(withState(row, false, false), Principal.SYSTEM);
                LOG.warn("Instrument {} (id {}) is in the database but not in market.instruments: it is loaded,"
                        + " but matching and market data are configured from the settings, so it cannot trade",
                        row.symbol(), row.id());
            }
        }
        int added = 0;
        for (final Instrument instrument : overlay.allInstruments()) {
            if (!storedIds.contains(instrument.id())) {
                write(instrument);
                added++;
            }
        }
        LOG.info("Instruments: {} loaded from the database, {} added to it", stored.size(), added);
    }

    /// Writes every later create and update through.
    ///
    /// @param service the instrument service
    public void register(final InstrumentService service) {
        service.onInstrumentCreated((instrument, by) -> later(instrument, by));
        service.onInstrumentUpdated((previous, current, by) -> later(current, by));
        service.onInstrumentHalted((instrument, by, reason) -> later(instrument, by));
        service.onInstrumentResumed((instrument, by, reason) -> later(instrument, by));
        service.onInstrumentSuspended((instrument, by, reason) -> later(instrument, by));
        service.onInstrumentUnsuspended((instrument, by, reason) -> later(instrument, by));
    }

    /// Writes the instrument on the store's thread, unless the change is a replay (a relay applying
    /// the primary's broadcast, which the primary has written).
    private void later(final Instrument instrument, final Principal by) {
        if (by.origin() != null && by.origin().startsWith("replay:")) {
            return;
        }
        executor.execute(() -> write(instrument));
    }

    @Override
    public void close() {
        if (ownsExecutor && executor instanceof ExecutorService es) {
            es.shutdown();
        }
    }

    private List<Instrument> readAll() {
        List<Instrument> rows = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT id, instrument_json FROM market_instruments WHERE instrument_json IS NOT NULL")) {
            while (rs.next()) {
                int id = rs.getInt(1);
                try {
                    rows.add(mapper.readValue(rs.getString(2), Instrument.class));
                } catch (final JacksonException e) {
                    throw new IllegalStateException("market_instruments row " + id + " cannot be read: "
                            + e.getOriginalMessage(), e);
                }
            }
        } catch (final SQLException e) {
            throw new IllegalStateException("market_instruments cannot be read: " + e.getMessage(), e);
        }
        return rows;
    }

    private void write(final Instrument i) {
        InstrumentReference r = i.reference();
        try (Connection conn = dataSource.getConnection()) {
            INSTRUMENTS.write(conn, List.of(Value.integer(i.id()), Value.text(i.symbol()),
                    Value.bigint(i.tickSize()), Value.bigint(i.minPrice()), Value.bigint(i.maxPrice()),
                    Value.bigint(i.minQty()), Value.bigint(i.maxQty()), Value.bigint(i.lotSize()),
                    Value.bool(i.priceBandEnabled()), Value.text(i.priceBandReference()),
                    Value.integer(i.priceBandWidthBps()), Value.bigint(i.maxOrderSize()),
                    Value.text(i.tradingMode().name()), Value.bigint(i.minDisplayQty()), Value.text(i.groupId()),
                    Value.text(r.securityType()), Value.text(r.securityId()),
                    Value.text(r.securityIdSource() == null ? null : r.securityIdSource().name()),
                    new Value(r.couponRate(), Types.DECIMAL),
                    new Value(r.maturityDate() == null ? null : Date.valueOf(r.maturityDate()), Types.DATE),
                    new Value(r.issueDate() == null ? null : Date.valueOf(r.issueDate()), Types.DATE),
                    Value.text(r.currency()), Value.bigint(i.createdAtNanos()), Value.bigint(i.updatedAtNanos()),
                    Value.text(mapper.writeValueAsString(i))));
        } catch (final SQLException | JacksonException e) {
            LOG.error("instrument.jdbc.store.write-failed instrumentId={}", i.id(), e);
        }
    }

    private static Instrument withState(final Instrument i, final boolean halted, final boolean suspended) {
        return new Instrument(i.id(), i.symbol(), i.tickSize(), i.minPrice(), i.maxPrice(), i.lotSize(),
                i.maxOrderSize(), i.tradingMode(), i.minQty(), i.maxQty(), i.priceBandEnabled(),
                i.priceBandReference(), i.priceBandWidthBps(), i.minDisplayQty(), halted, suspended, i.groupId(),
                i.createdAtNanos(), i.updatedAtNanos(), i.configOverrides(), i.reference());
    }
}
