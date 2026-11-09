package com.soliscode.market.audit;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/// T-0309 (RQ-9): a best-execution record as one JSON line, as [FileAuditStore] writes it and
/// [FileBestExecutionRecords] reads it back: `{"record": {...}, "tradeDate": n, "source": n,
/// "position": n}`, the record's fields as [com.soliscode.market.api.RfqBestExecution] names them
/// (prices fixed-point, times epoch ms, codes as numbers).
///
/// Thread safety: safe for concurrent use (the mapper is immutable).
public final class BestExecutionJson {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private BestExecutionJson() {
    }

    /// The record as one line, without a line end.
    ///
    /// @param record the record
    /// @return the line
    public static String format(final BestExecutionRecord record) {
        return MAPPER.writeValueAsString(record);
    }

    /// A line read back.
    ///
    /// @param line the line
    /// @return the record
    /// @throws IllegalArgumentException if the line is not a record
    public static BestExecutionRecord parse(final String line) {
        try {
            return MAPPER.readValue(line, BestExecutionRecord.class);
        } catch (final JacksonException e) {
            throw new IllegalArgumentException("Not a best-execution record: " + e.getOriginalMessage(), e);
        }
    }
}
