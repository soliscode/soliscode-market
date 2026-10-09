package com.soliscode.market.session;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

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

    private static final Logger log = LoggerFactory.getLogger(JdbcReferencePriceStore.class);

    private static final String SELECT_SQL =
            "SELECT instrument_id, clob_last_px, rfq_last_px, last_update_source "
                    + "FROM market_reference_prices";

    private static final String UPSERT_SQL =
            "INSERT INTO market_reference_prices "
                    + "(instrument_id, clob_last_px, rfq_last_px, last_update_source, updated_at) "
                    + "VALUES (?, ?, ?, ?, ?) "
                    + "ON CONFLICT (instrument_id) DO UPDATE SET "
                    + "clob_last_px = EXCLUDED.clob_last_px, "
                    + "rfq_last_px = EXCLUDED.rfq_last_px, "
                    + "last_update_source = EXCLUDED.last_update_source, "
                    + "updated_at = EXCLUDED.updated_at";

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
            log.info("Loaded {} reference price entries from JDBC", count);
        } catch (SQLException e) {
            log.error("Failed to load reference prices from JDBC", e);
        }
    }

    @Override
    public void persist(final LastTradePriceCache cache) {
        // Iteration is supplied by market-app which knows the instrument list.
        log.warn("JdbcReferencePriceStore.persist() called without instrument list — "
                 + "use persistEntry() from market-app during shutdown");
    }

    /// Upserts reference prices for a single instrument. Called by market-app during shutdown.
    ///
    /// @param instrumentId the instrument identifier
    /// @param clobLastPx the last CLOB trade price (fixed-point x 10,000)
    /// @param rfqLastPx the last RFQ trade price (fixed-point x 10,000)
    /// @param lastUpdateSource the source that last updated the price (0=CLOB, 1=RFQ)
    public void persistEntry(final int instrumentId, final long clobLastPx, final long rfqLastPx,
            final int lastUpdateSource) {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(UPSERT_SQL)) {
            ps.setInt(1, instrumentId);
            ps.setLong(2, clobLastPx);
            ps.setLong(3, rfqLastPx);
            ps.setInt(4, lastUpdateSource);
            ps.setLong(5, venueClock.millis());
            ps.executeUpdate();
        } catch (SQLException e) {
            log.error("Failed to persist reference price for instrumentId={}", instrumentId, e);
        }
    }
}
