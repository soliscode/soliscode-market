/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0309 (RQ-9): an immutable [RfqEvent#BEST_EXECUTION] holding its record: what a journal that
/// keeps events as objects (Topology A's ring) holds in place of the engine's reused event, and what
/// a durable journal's entry reads back as.
///
/// @param record the record
/// @param schemaVersion the schema version the entry was written under, or 0 when never encoded
/// @param recordNumber ADR 066: the output record's number it was copied from on a cluster, else 0
/// @param logIncarnation ADR 066: the output record's log incarnation on a cluster, else 0
public record RfqBestExecutionEvent(RfqBestExecution record, int schemaVersion, long recordNumber,
                                    long logIncarnation) implements RfqEvent {

    /// An event read back under `schemaVersionArg`, from no cluster's record.
    ///
    /// @param recordArg the record
    /// @param schemaVersionArg the schema version the entry was written under
    public RfqBestExecutionEvent(final RfqBestExecution recordArg, final int schemaVersionArg) {
        this(recordArg, schemaVersionArg, 0L, 0L);
    }

    /// An event for a record that was never encoded.
    ///
    /// @param recordArg the record
    public RfqBestExecutionEvent(final RfqBestExecution recordArg) {
        this(recordArg, 0);
    }

    @Override
    public int eventType() {
        return BEST_EXECUTION;
    }

    @Override
    public int targetSessionId() {
        return 0;
    }

    @Override
    public int status() {
        return 0;
    }

    @Override
    public long rfqId() {
        return record.rfqId();
    }

    @Override
    public long quoteId() {
        return 0L;
    }

    @Override
    public int instrumentId() {
        return record.instrumentId();
    }

    @Override
    public int side() {
        return 0;
    }

    @Override
    public long price() {
        return 0L;
    }

    @Override
    public long quantity() {
        return 0L;
    }

    @Override
    public long transactTimeMs() {
        return record.endTimeMs();
    }

    @Override
    public RfqBestExecutionView bestExecution() {
        return record;
    }
}
