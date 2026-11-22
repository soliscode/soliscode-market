/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;

import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionRecords;

/// T-0309 (RQ-9): the best-execution records [JdbcAuditStore] keeps in `market_rfq_best_execution`,
/// read back for the admin API. The store never keeps an RFQ's incomplete record beside its complete
/// one. A day's records are ordered by their end and the row's id, a total order, so pages neither
/// repeat nor skip. Runs on H2 and PostgreSQL.
///
/// Thread safety: safe for concurrent use.
public final class JdbcBestExecutionRecords implements RfqBestExecutionRecords {

    private static final String FIND_SQL = "SELECT record_json FROM market_rfq_best_execution WHERE rfq_id = ? "
            + "ORDER BY incomplete ASC, venue_start_ms DESC, end_time_ms DESC, id DESC FETCH FIRST 1 ROWS ONLY";
    private static final String DATE_SQL = "SELECT record_json FROM market_rfq_best_execution WHERE trade_date = ? "
            + "ORDER BY end_time_ms, id OFFSET ? ROWS FETCH NEXT ? ROWS ONLY";

    private final DataSource dataSource;

    /// Creates the reader.
    ///
    /// @param dataSourceArg the venue's database
    public JdbcBestExecutionRecords(final DataSource dataSourceArg) {
        this.dataSource = dataSourceArg;
    }

    @Override
    public Optional<RfqBestExecution> find(final long rfqId) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(FIND_SQL)) {
            ps.setLong(1, rfqId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(BestExecutionJson.parse(rs.getString(1)).record()) : Optional.empty();
            }
        } catch (final SQLException | IllegalArgumentException e) {
            throw new ReadFailedException("Failed to read the best-execution record of RFQ " + rfqId, e);
        }
    }

    @Override
    public Page forDate(final LocalDate date, final int offset, final int limit) {
        int tradeDate = date.getYear() * 10_000 + date.getMonthValue() * 100 + date.getDayOfMonth();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(DATE_SQL)) {
            ps.setInt(1, tradeDate);
            ps.setInt(2, offset);
            ps.setInt(3, limit + 1);
            List<RfqBestExecution> records = new ArrayList<>();
            boolean more = false;
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (records.size() == limit) {
                        more = true;
                        break;
                    }
                    records.add(BestExecutionJson.parse(rs.getString(1)).record());
                }
            }
            return new Page(records, more);
        } catch (final SQLException | IllegalArgumentException e) {
            throw new ReadFailedException("Failed to read the best-execution records of " + date, e);
        }
    }
}
