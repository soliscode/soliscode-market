/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;

/// JDBC-backed implementation of `ReferencePriceStore`.
///
/// Reads from and writes to the `market_reference_prices` table.
///
/// Schema:
/// {@code (instrument_id INT PRIMARY KEY, clob_last_px BIGINT, rfq_last_px BIGINT,
///   last_update_source INT, updated_at BIGINT)}
public final class JdbcReferencePriceStore implements VenueClockAware, ReferencePriceStore {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcReferencePriceStore.class);

    private static final String SELECT_SQL =
            "SELECT instrument_id, clob_last_px, rfq_last_px, last_update_source "
                    + "FROM market_reference_prices";

    /// T-0296: an update, then an insert if no row was updated, so that the store runs on H2 and on
    /// PostgreSQL (`ON CONFLICT … DO UPDATE` is PostgreSQL only). The store writes from one thread.
    private static final String UPDATE_SQL =
            "UPDATE market_reference_prices SET clob_last_px = ?, rfq_last_px = ?, last_update_source = ?, "
                    + "updated_at = ? WHERE instrument_id = ?";

    private static final String INSERT_SQL =
            "INSERT INTO market_reference_prices "
                    + "(instrument_id, clob_last_px, rfq_last_px, last_update_source, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?)";

    private final DataSource dataSource;

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates a store backed by the given JDBC data source.
    ///
    /// @param dataSourceArg the JDBC data source for reading and writing reference prices
    public JdbcReferencePriceStore(final DataSource dataSourceArg) {
        this.dataSource = dataSourceArg;
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    @Override
    public void loadInto(final LastTradePriceCache cache) {
        try (Connection conn = dataSource.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(SELECT_SQL)) {
            int count = 0;
            while (rs.next()) {
                int instrumentId    = rs.getInt("instrument_id");
                long clobLastPx     = rs.getLong("clob_last_px");
                long rfqLastPx      = rs.getLong("rfq_last_px");
                cache.seed(instrumentId, clobLastPx, rfqLastPx);
                count++;
            }
            LOG.info("Loaded {} reference price entries from JDBC", count);
        } catch (final SQLException e) {
            LOG.error("Failed to load reference prices from JDBC", e);
        }
    }

    @Override
    public void persist(final LastTradePriceCache cache) {
        // Iteration is supplied by market-app which knows the instrument list.
        LOG.warn("JdbcReferencePriceStore.persist() called without instrument list — "
                 + "use persistEntry() from market-app during shutdown");
    }

    /// Upserts reference prices for a single instrument. Called by market-app during shutdown.
    ///
    /// @param instrumentId the instrument identifier
    /// @param clobLastPx the last CLOB trade price ([com.soliscode.market.api.PriceScale])
    /// @param rfqLastPx the last RFQ trade price ([com.soliscode.market.api.PriceScale])
    /// @param lastUpdateSource the source that last updated the price (0=CLOB, 1=RFQ)
    public void persistEntry(final int instrumentId, final long clobLastPx, final long rfqLastPx,
            final int lastUpdateSource) {
        // T-0296: the column holds 'CLOB' or 'RFQ', and updated_at is a TIMESTAMP.
        String source = lastUpdateSource == 1 ? "RFQ" : "CLOB";
        Timestamp updatedAt = new Timestamp(venueClock.millis());
        try (Connection conn = dataSource.getConnection()) {
            int updated;
            try (PreparedStatement ps = conn.prepareStatement(UPDATE_SQL)) {
                ps.setLong(1, clobLastPx);
                ps.setLong(2, rfqLastPx);
                ps.setString(3, source);
                ps.setTimestamp(4, updatedAt);
                ps.setInt(5, instrumentId);
                updated = ps.executeUpdate();
            }
            if (updated == 0) {
                try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                    ps.setInt(1, instrumentId);
                    ps.setLong(2, clobLastPx);
                    ps.setLong(3, rfqLastPx);
                    ps.setString(4, source);
                    ps.setTimestamp(5, updatedAt);
                    ps.executeUpdate();
                }
            }
        } catch (final SQLException e) {
            LOG.error("Failed to persist reference price for instrumentId={}", instrumentId, e);
        }
    }
}
