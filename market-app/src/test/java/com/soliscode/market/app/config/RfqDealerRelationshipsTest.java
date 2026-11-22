/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0311 (RQ-11): the firms' RFQ dealer relationships on the JDBC source, from
/// `market_firm_rfq_dealer_firms` (V14), and the rows start-up refuses.
@Tag("unit")
class RfqDealerRelationshipsTest {

    private static Connection database(final String name) throws SQLException {
        Connection c = DriverManager.getConnection("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TABLE market_firms (firm_id INTEGER PRIMARY KEY)");
            s.execute("CREATE TABLE market_firm_rfq_dealer_firms (firm_id INTEGER NOT NULL, "
                    + "dealer_firm_id INTEGER NOT NULL, PRIMARY KEY (firm_id, dealer_firm_id))");
            s.execute("INSERT INTO market_firms VALUES (1), (2), (3)");
        }
        return c;
    }

    /// The settings' relationships, under the ids the membership bootstrap gives: an explicit id, else
    /// the next after the highest so far.
    @Test
    @DisplayName("the settings relationships are under each firms id")
    void theSettingsRelationshipsAreUnderEachFirmsId() {
        java.util.List<FirmsProperties.Firm> firms = new java.util.ArrayList<>();
        firms.add(new FirmsProperties.Firm("AUTO_ONE", null, false, null, java.util.List.of(5)));
        firms.add(new FirmsProperties.Firm("TEN", 10, false, null, java.util.List.of(1)));
        firms.add(null);
        firms.add(new FirmsProperties.Firm(null, 20, false, null, java.util.List.of(1)));
        firms.add(new FirmsProperties.Firm("AUTO_ELEVEN", null, false, null, java.util.List.of(10)));
        firms.add(new FirmsProperties.Firm("EMPTY", 30, false, null, java.util.List.of()));
        firms.add(new FirmsProperties.Firm("NONE", 31, false, null, null));

        RfqDealerRelationships relationships = RfqDealerRelationships.fromSettings(new FirmsProperties(firms));

        assertThat(relationships.mayAsk(1, 5)).isTrue();
        assertThat(relationships.mayAsk(1, 10)).isFalse();
        assertThat(relationships.mayAsk(10, 1)).isTrue();
        assertThat(relationships.mayAsk(10, 5)).isFalse();
        assertThat(relationships.has(11)).as("after 10, the next id").isTrue();
        assertThat(relationships.mayAsk(11, 10)).isTrue();
        assertThat(relationships.has(20)).as("a firm with no name is left out").isFalse();
        assertThat(relationships.has(30)).isFalse();
        assertThat(relationships.has(31)).isFalse();
        assertThat(RfqDealerRelationships.fromSettings(null).has(1)).isFalse();
        assertThat(RfqDealerRelationships.fromSettings(new FirmsProperties(null)).has(1)).isFalse();
    }

    @Test
    @DisplayName("the tables rows are each firms relationships")
    void theTablesRowsAreEachFirmsRelationships() throws SQLException {
        try (Connection c = database("rel-ok"); Statement s = c.createStatement()) {
            s.execute("INSERT INTO market_firm_rfq_dealer_firms VALUES (1, 2), (1, 3)");

            RfqDealerRelationships relationships = RfqDealerRelationships.fromDatabase(c);

            assertThat(relationships.mayAsk(1, 2)).isTrue();
            assertThat(relationships.mayAsk(1, 3)).isTrue();
            assertThat(relationships.mayAsk(1, 4)).isFalse();
            assertThat(relationships.has(2)).isFalse();
            assertThat(relationships.mayAsk(2, 1)).isTrue();
        }
    }

    @Test
    @DisplayName("a row naming no firm or the firm itself is refused")
    void aRowNamingNoFirmOrTheFirmItselfIsRefused() throws SQLException {
        try (Connection c = database("rel-bad"); Statement s = c.createStatement()) {
            s.execute("INSERT INTO market_firm_rfq_dealer_firms VALUES (1, 9), (2, 2)");

            assertThatThrownBy(() -> RfqDealerRelationships.fromDatabase(c))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("firm 1 names dealer firm 9, which no firm has")
                    .hasMessageContaining("firm 2 names itself");
        }
    }
}
