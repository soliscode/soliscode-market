/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewFirmRequest;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.test.SharedPortAllocator;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0296: a venue with `market.config.source=JDBC` starts on an empty database. Flyway builds
/// the schema to the latest version, and runtime edits reach their tables through the JDBC
/// writers. Before, the migration failed at V6 and the venue did not start.
///
/// Boots its own Topology A venue on an in-memory H2 database in PostgreSQL mode. The writers'
/// SQL on PostgreSQL itself is covered by `PostgresJdbcSchemaContractTest` (market-app).
@Tag("system")
class JdbcConfigSourceSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Principal ADMIN =
            new Principal("rest-admin", Set.of("VENUE_OPERATOR"), "test:jdbc-source");

    private static ConfigurableApplicationContext venue;

    @BeforeAll
    static void startVenueOnAnEmptyDatabase() throws Exception {
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + SharedPortAllocator.allocate(),
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("jdbc-source-dc-"),
                        "--market.transport.type=IN_PROCESS",
                        "--market.persistence.enabled=false",
                        "--market.metrics.enabled=false",
                        "--market.config.source=JDBC",
                        "--market.config.datasource.url=jdbc:h2:mem:jdbc-source-" + System.nanoTime()
                                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
                                + ";NON_KEYWORDS=KEY,VALUE",
                        "--market.config.datasource.username=sa",
                        "--market.config.datasource.password=");
    }

    @AfterAll
    static void stopVenue() {
        if (venue != null) {
            venue.close();
            venue = null;
        }
    }

    @Test
    @DisplayName("the empty database is migrated to the latest version")
    void theEmptyDatabaseIsMigratedToTheLatestVersion() {
        Flyway flyway = venue.getBean(Flyway.class);
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("23"); // T-0522: V23
    }

    @Test
    @DisplayName("a firm and a group created at runtime reach their tables")
    void aFirmAndAGroupCreatedAtRuntimeReachTheirTables() throws Exception {
        venue.getBean(MembershipService.class)
                .createFirm(new NewFirmRequest(9601, "JDBC Firm", false), ADMIN, "jdbc source test")
                .get(5, TimeUnit.SECONDS);
        venue.getBean(InstrumentGroupService.class)
                .createGroup(new NewGroupRequest("JDBCGRP", "JDBC Group", null, null, null, null, null, null),
                        ADMIN, "jdbc source test")
                .get(5, TimeUnit.SECONDS);

        assertThat(awaitRow("SELECT name FROM market_firms WHERE firm_id = 9601")).isEqualTo("JDBC Firm");
        assertThat(awaitRow("SELECT name FROM market_instrument_groups WHERE group_id = 'JDBCGRP'"))
                .isEqualTo("JDBC Group");
    }

    /// The first column of the query's first row, once it exists (the writers are asynchronous),
    /// or `null` if none appears in time.
    private static @Nullable String awaitRow(final String sql) throws Exception {
        DataSource ds = venue.getBean(DataSource.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        do {
            try (Connection conn = ds.getConnection(); Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        } while (System.nanoTime() < deadline);
        return null;
    }
}
