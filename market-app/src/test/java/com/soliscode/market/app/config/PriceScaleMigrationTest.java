/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0290 (ADR 046): the Flyway migration V8 converts the JDBC reference prices from the scale of
/// 10⁴ to 10⁹ and records the scale.
@Tag("integration")
class PriceScaleMigrationTest {

    @Test
    @DisplayName("reference prices written at four decimals are converted to nine")
    void referencePricesWrittenAtFourDecimalsAreConvertedToNine() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setUrl("jdbc:h2:mem:price-scale-" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;NON_KEYWORDS=KEY,VALUE");
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").target("7").load().migrate();
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("INSERT INTO market_instruments (id, symbol, tick_size) VALUES (1, 'UST10Y', 1)");
            st.execute("INSERT INTO market_reference_prices (instrument_id, clob_last_px, rfq_last_px,"
                    + " last_update_source) VALUES (1, 995156, 1000000, 'CLOB')");
        }

        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT clob_last_px, rfq_last_px FROM market_reference_prices")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1)).as("99.5156").isEqualTo(99_515_600_000L);
                assertThat(rs.getLong(2)).as("100").isEqualTo(100_000_000_000L);
            }
            try (ResultSet rs = st.executeQuery("SELECT decimals FROM market_price_scale")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(9);
            }
        }
    }
}
