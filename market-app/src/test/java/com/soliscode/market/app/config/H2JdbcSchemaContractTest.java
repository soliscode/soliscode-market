/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;

/// T-0296: [JdbcSchemaContract] on H2 in PostgreSQL mode, a new in-memory database per test.
@Tag("integration")
class H2JdbcSchemaContractTest extends JdbcSchemaContract {

    @Override
    protected DataSource emptyDatabase() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setUrl("jdbc:h2:mem:jdbc-contract-" + System.nanoTime()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;NON_KEYWORDS=KEY,VALUE");
        return ds;
    }
}
