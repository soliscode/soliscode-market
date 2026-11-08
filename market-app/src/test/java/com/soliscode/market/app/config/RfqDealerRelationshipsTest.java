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
