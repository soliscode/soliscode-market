/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/// T-0309 (RQ-9): a best-execution record as one JSON line, as [FileAuditStore] writes it and
/// [FileBestExecutionRecords] reads it back: `{"record": {...}, "tradeDate": n, "source": n,
/// "position": n, "logIncarnation": n, "count": n, "recordNumber": n, "logPosition": n}` (T-0617: the identity of
/// RFQ's output record; a line written before reads them as 0), the record's fields as
/// [com.soliscode.market.api.RfqBestExecution] names them
/// (prices fixed-point, times epoch ms, codes as numbers).
///
/// Thread safety: safe for concurrent use (the mapper is immutable).
public final class BestExecutionJson {

    /// T-0312: a field a record gained since a line was written reads as its default (a line written
    /// before T-0312 has no `tradeSide`, which reads as 0, none); Jackson 3 refuses a missing primitive
    /// otherwise.
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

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
