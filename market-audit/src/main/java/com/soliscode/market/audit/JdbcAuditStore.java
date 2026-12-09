/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqBestExecutionView;

/// T-0307 (ADR 049): audit trade records in the table `market_trade_records`, each keyed by its
/// source and position (`shard_id`, `seq_no`) and written once (T-0524, ADR 063: by `shard_id`,
/// `log_incarnation`, `seq_no` and `record_n`: a matching cluster's output record by its shard, incarnation,
/// command number and count, and a queue's by its source and index with incarnation and count 0), with
/// each durable source's position in `audit_watermarks` (T-0524: each shard's place in
/// `audit_output_places`) in the same transaction: a restart resumes after the position, and a replay
/// writes nothing twice. Runs on H2 and PostgreSQL (T-0296).
///
/// T-0309 (RQ-9): best-execution records go to `market_rfq_best_execution` (migration V16; T-0617, V25: keyed by
/// `shard_id`, `log_incarnation`, `seq_no` and `record_n`, an RFQ output record's identity), keyed the
/// same way and checked before each insert, so a replay writes nothing twice and no duplicate rolls a
/// batch back. An incomplete record whose RFQ already has a complete row is not written; a complete
/// record removes the incomplete rows of its RFQ (partial records exist only with persistence, where
/// RFQ ids are unique across runs).
public final class JdbcAuditStore implements AuditStore {

    /// T-0309: the length of `record_json` (V16).
    static final int MAX_RECORD_JSON = 1_000_000;

    private static final String EXISTS_SQL = "SELECT 1 FROM market_trade_records WHERE shard_id = ? AND seq_no = ?"
            + " AND log_incarnation = ? AND record_n = ?";
    private static final String INSERT_SQL = "INSERT INTO market_trade_records "
            + "(shard_id, seq_no, log_incarnation, record_n, record_no, log_position, mechanism, exec_type, trade_id,"
            + " ref_trade_id, order_id, account_id, instrument_id, side, fill_price, fill_qty, cum_qty, leaves_qty,"
            + " transact_time_ms, trade_date, timestamp_nanos) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String PLACE_SQL = "SELECT incarnation, command_no, record_n, record_no, log_position "
            + "FROM audit_output_places WHERE shard_id = ? AND first_incarnation = ?";
    private static final String UPDATE_PLACE_SQL = "UPDATE audit_output_places SET incarnation = ?, command_no = ?,"
            + " record_n = ?, record_no = ?, log_position = ?, updated_at = CURRENT_TIMESTAMP"
            + " WHERE shard_id = ? AND first_incarnation = ?";
    private static final String INSERT_PLACE_SQL = "INSERT INTO audit_output_places (incarnation, command_no, record_n,"
            + " record_no, log_position, updated_at, shard_id, first_incarnation)"
            + " VALUES (?, ?, ?, ?, ?, CURRENT_TIMESTAMP, ?, ?)";
    private static final Logger LOG = LoggerFactory.getLogger(JdbcAuditStore.class);
    /// T-0617 (ADR 067, section 4): a best-execution row's identity, as a trade record's (V25).
    private static final String BX_EXISTS_SQL = "SELECT 1 FROM market_rfq_best_execution WHERE shard_id = ?"
            + " AND seq_no = ? AND log_incarnation = ? AND record_n = ?";
    private static final String BX_COMPLETE_EXISTS_SQL =
            "SELECT 1 FROM market_rfq_best_execution WHERE rfq_id = ? AND incomplete = FALSE";
    private static final String BX_DELETE_INCOMPLETE_SQL =
            "DELETE FROM market_rfq_best_execution WHERE rfq_id = ? AND incomplete = TRUE";
    private static final String BX_INSERT_SQL = "INSERT INTO market_rfq_best_execution "
            + "(shard_id, seq_no, log_incarnation, record_n, record_number, log_position, venue_start_ms, rfq_id,"
            + " trade_date, instrument_id, outcome, open_time_ms, end_time_ms, trade_id, cover_price, dealers_asked,"
            + " dealers_answering, incomplete, record_json) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String POSITION_SQL = "SELECT position FROM audit_watermarks WHERE shard_id = ?";
    private static final String UPDATE_POSITION_SQL =
            "UPDATE audit_watermarks SET position = ?, updated_at = CURRENT_TIMESTAMP WHERE shard_id = ?";
    private static final String INSERT_POSITION_SQL =
            "INSERT INTO audit_watermarks (shard_id, position, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP)";

    private final DataSource dataSource;

    /// Creates the store.
    ///
    /// @param dataSourceArg the venue's database
    public JdbcAuditStore(final DataSource dataSourceArg) {
        this.dataSource = dataSourceArg;
    }

    @Override
    public long position(final int source) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(POSITION_SQL)) {
            ps.setInt(1, source);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : -1L;
            }
        } catch (final SQLException e) {
            throw new AuditWriteException("Failed to read the audit position of source " + source, e);
        }
    }

    @Override
    public @Nullable OutputPlace outputPlace(final int shard, final long firstIncarnation) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(PLACE_SQL)) {
            ps.setInt(1, shard);
            ps.setLong(2, firstIncarnation);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new OutputPlace(firstIncarnation, rs.getLong(1), shard, rs.getLong(2), rs.getInt(3),
                        rs.getLong(4), rs.getLong(5)) : null;
            }
        } catch (final SQLException e) {
            throw new AuditWriteException("Failed to read the audit place of shard " + shard, e);
        }
    }

    @Override
    public void writeOutput(final List<? extends AuditRecord> records, final List<OutputPlace> places) {
        try (Connection conn = dataSource.getConnection()) {
            boolean autoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                for (final AuditRecord record : records) {
                    switch (record) {
                        case TradeRecord trade -> insert(conn, trade);
                        case BestExecutionRecord bestExecution -> insert(conn, bestExecution);
                    }
                }
                for (final OutputPlace place : places) {
                    keepPlace(conn, place);
                }
                conn.commit();
            } catch (final SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(autoCommit);
            }
        } catch (final SQLException e) {
            throw new AuditWriteException("Failed to write " + records.size() + " audit record(s) of the output", e);
        }
    }

    @Override
    public void write(final List<? extends AuditRecord> records, final int source, final long position) {
        try (Connection conn = dataSource.getConnection()) {
            boolean autoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                for (final AuditRecord record : records) {
                    switch (record) {
                        case TradeRecord trade -> insert(conn, trade);
                        case BestExecutionRecord bestExecution -> insert(conn, bestExecution);
                    }
                }
                if (source >= 0) {
                    keepPosition(conn, source, position);
                }
                conn.commit();
            } catch (final SQLException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(autoCommit);
            }
        } catch (final SQLException e) {
            throw new AuditWriteException("Failed to write " + records.size() + " audit record(s)", e);
        }
    }

    private static void insert(final Connection conn, final TradeRecord record) throws SQLException {
        // A record read from a queue on disk has a position, and is written once; a fed one (position 0)
        // is not keyed.
        boolean keyed = record.position() != 0L;
        if (keyed) {
            try (PreparedStatement ps = conn.prepareStatement(EXISTS_SQL)) {
                ps.setInt(1, record.source());
                ps.setLong(2, record.position());
                ps.setLong(3, record.logIncarnation());
                ps.setInt(4, record.count());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return;
                    }
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
            int col = 1;
            if (keyed) {
                ps.setInt(col++, record.source());
                ps.setLong(col++, record.position());
                ps.setLong(col++, record.logIncarnation());
                ps.setInt(col++, record.count());
            } else {
                ps.setNull(col++, Types.INTEGER);
                ps.setNull(col++, Types.BIGINT);
                ps.setNull(col++, Types.BIGINT);
                ps.setNull(col++, Types.INTEGER);
            }
            ps.setLong(col++, record.recordNumber());
            ps.setLong(col++, record.logPosition());
            ps.setString(col++, record.mechanismName());
            ps.setInt(col++, record.execType());
            ps.setLong(col++, record.tradeId());
            ps.setLong(col++, record.refTradeId());
            ps.setLong(col++, record.orderId());
            ps.setInt(col++, record.accountId());
            ps.setInt(col++, record.instrumentId());
            ps.setInt(col++, record.side());
            ps.setBigDecimal(col++, PriceScale.toBigDecimal(record.price()));
            ps.setLong(col++, record.quantity());
            ps.setLong(col++, record.cumulativeQuantity());
            ps.setLong(col++, record.leavesQuantity());
            ps.setLong(col++, record.transactTimeMs());
            ps.setInt(col++, record.tradeDate());
            ps.setLong(col, record.transactTimeMs() * 1_000_000L);
            ps.executeUpdate();
        }
    }

    private static void insert(final Connection conn, final BestExecutionRecord bx) throws SQLException {
        RfqBestExecution record = bx.record();
        boolean keyed = bx.position() != 0L;
        if (keyed && exists(conn, bx)) {
            return;
        }
        if (record.incomplete()) {
            try (PreparedStatement ps = conn.prepareStatement(BX_COMPLETE_EXISTS_SQL)) {
                ps.setLong(1, record.rfqId());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return;
                    }
                }
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement(BX_DELETE_INCOMPLETE_SQL)) {
                ps.setLong(1, record.rfqId());
                ps.executeUpdate();
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(BX_INSERT_SQL)) {
            int col = 1;
            if (keyed) {
                ps.setInt(col++, bx.source());
                ps.setLong(col++, bx.position());
                ps.setLong(col++, bx.logIncarnation());
                ps.setInt(col++, bx.count());
            } else {
                ps.setNull(col++, Types.INTEGER);
                ps.setNull(col++, Types.BIGINT);
                ps.setNull(col++, Types.BIGINT);
                ps.setNull(col++, Types.INTEGER);
            }
            ps.setLong(col++, bx.recordNumber());
            ps.setLong(col++, bx.logPosition());
            ps.setLong(col++, record.venueStartTimeMs());
            ps.setLong(col++, record.rfqId());
            ps.setInt(col++, bx.tradeDate());
            ps.setInt(col++, record.instrumentId());
            ps.setString(col++, RfqBestExecutionView.outcomeName(record.outcome()));
            ps.setLong(col++, record.openTimeMs());
            ps.setLong(col++, record.endTimeMs());
            ps.setLong(col++, record.tradeId());
            ps.setBigDecimal(col++, PriceScale.toBigDecimal(record.coverPrice()));
            ps.setInt(col++, record.dealersAsked());
            ps.setInt(col++, record.dealersAnswering());
            ps.setBoolean(col++, record.incomplete());
            ps.setString(col, fitted(bx));
            ps.executeUpdate();
        }
    }

    /// The record's JSON, within `record_json`'s length (V16: 1,000,000 characters). A record too long
    /// for it (both caps near 1,024 and very long dealer QuoteIDs) is kept without its quotes, counted
    /// as not listed, and logged at ERROR: a record that never fits would otherwise be retried forever
    /// and stall the RFQ source.
    static String fitted(final BestExecutionRecord bx) {
        String json = BestExecutionJson.format(bx);
        if (json.length() <= MAX_RECORD_JSON) {
            return json;
        }
        RfqBestExecution r = bx.record();
        LOG.error("Best-execution record of RFQ {} is {} characters, above the table's {}: kept without its {} "
                + "quote(s)", r.rfqId(), json.length(), MAX_RECORD_JSON, r.quotes().size());
        RfqBestExecution trimmed = new RfqBestExecution(r.venueStartTimeMs(), r.rfqId(), r.instrumentId(), r.side(),
                r.quantity(), r.quoteType(), r.requesterParticipantId(), r.requesterFirmId(), r.requesterAccountId(),
                r.executionMode(), r.presentation(), r.selectionStrategy(), r.openTimeMs(), r.quotingClosedTimeMs(),
                r.endTimeMs(), r.timeInCompetitionMs(), r.outcome(), r.endText(), r.tradeId(), r.executedQuoteId(),
                r.tradePrice(), r.tradeQuantity(), r.tradeSide(), r.coverPrice(), r.coverQuoteId(), r.dealersAsked(),
                r.firmsAsked(), r.dealersAnswering(), r.dealersQuoting(), r.dealersPassing(),
                r.quotesNotListed() + r.quotes().size(), r.incomplete(), r.venueRfqId(), r.requesterCompId(),
                r.quoteReqId(), r.dealers(), List.of());
        return BestExecutionJson.format(bx.withRecord(trimmed));
    }

    /// Whether a best-execution row of the record's identity is kept (T-0617: by its output record's identity).
    private static boolean exists(final Connection conn, final BestExecutionRecord bx) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(BX_EXISTS_SQL)) {
            ps.setInt(1, bx.source());
            ps.setLong(2, bx.position());
            ps.setLong(3, bx.logIncarnation());
            ps.setInt(4, bx.count());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void keepPosition(final Connection conn, final int source, final long position)
            throws SQLException {
        int updated;
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_POSITION_SQL)) {
            ps.setLong(1, position);
            ps.setInt(2, source);
            updated = ps.executeUpdate();
        }
        if (updated == 0) {
            try (PreparedStatement ps = conn.prepareStatement(INSERT_POSITION_SQL)) {
                ps.setInt(1, source);
                ps.setLong(2, position);
                ps.executeUpdate();
            }
        }
    }

    private static void keepPlace(final Connection conn, final OutputPlace place) throws SQLException {
        int updated;
        try (PreparedStatement ps = conn.prepareStatement(UPDATE_PLACE_SQL)) {
            setPlace(ps, place);
            updated = ps.executeUpdate();
        }
        if (updated == 0) {
            try (PreparedStatement ps = conn.prepareStatement(INSERT_PLACE_SQL)) {
                setPlace(ps, place);
                ps.executeUpdate();
            }
        }
    }

    /// The place's fields, in the order the update and the insert both take them.
    private static void setPlace(final PreparedStatement ps, final OutputPlace place) throws SQLException {
        ps.setLong(1, place.incarnation());
        ps.setLong(2, place.commandNumber());
        ps.setInt(3, place.count());
        ps.setLong(4, place.recordNumber());
        ps.setLong(5, place.logPosition());
        ps.setInt(6, place.shard());
        ps.setLong(7, place.firstIncarnation());
    }

    @Override
    public void close() {
        // The DataSource is the venue's.
    }
}
