/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqBestExecutionRecords;
import com.soliscode.market.audit.AuditStore;
import com.soliscode.market.audit.FileAuditStore;
import com.soliscode.market.audit.FileBestExecutionRecords;
import com.soliscode.market.audit.JdbcAuditStore;
import com.soliscode.market.audit.JdbcBestExecutionRecords;
import com.soliscode.market.audit.TradeRecordFormatter;

/// T-0309 (Feature 011 design "Exported through the admin API"): which store audit records go to, the
/// one choice the recorder ([AuditConfiguration]) and the admin API's reader ([AdminConfiguration])
/// share, so that they never write and read different stores: the `market_trade_records` and
/// `market_rfq_best_execution` tables where persistence is on and a DataSource exists, else the daily
/// files in `{market.eod.output-dir}/audit`.
final class AuditStores {

    private AuditStores() {
    }

    /// The store the recorder writes.
    ///
    /// @param persistence persistence properties, where there are some
    /// @param dataSource the venue's database, where there is one
    /// @param eod end-of-day properties
    /// @return the store
    static AuditStore store(final @Nullable PersistenceProperties persistence, final @Nullable DataSource dataSource,
                            final EodProperties eod) {
        DataSource db = jdbc(persistence, dataSource);
        return db != null ? new JdbcAuditStore(db) : new FileAuditStore(dir(eod), TradeRecordFormatter.Format.CSV);
    }

    /// The best-execution records the store keeps, read back.
    ///
    /// @param persistence persistence properties, where there are some
    /// @param dataSource the venue's database, where there is one
    /// @param eod end-of-day properties
    /// @return the reader
    static RfqBestExecutionRecords bestExecutionRecords(final @Nullable PersistenceProperties persistence,
                                                        final @Nullable DataSource dataSource,
                                                        final EodProperties eod) {
        DataSource db = jdbc(persistence, dataSource);
        return db != null ? new JdbcBestExecutionRecords(db) : new FileBestExecutionRecords(dir(eod));
    }

    /// The audit directory: `{market.eod.output-dir}/audit`, else `{java.io.tmpdir}/market-audit`.
    ///
    /// @param eod end-of-day properties
    /// @return the directory
    static Path dir(final EodProperties eod) {
        if (eod.outputDir() != null) {
            return Path.of(eod.outputDir(), "audit");
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "market-audit");
    }

    private static @Nullable DataSource jdbc(final @Nullable PersistenceProperties persistence,
                                             final @Nullable DataSource dataSource) {
        return persistence != null && persistence.enabled() ? dataSource : null;
    }
}
