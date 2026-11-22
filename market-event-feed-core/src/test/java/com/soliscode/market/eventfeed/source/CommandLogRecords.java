/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.source;

/// Builds [CommandLogRecord]s for projection tests.
public final class CommandLogRecords {

    private CommandLogRecords() {
    }

    /// Returns a record holding `payload` under `sequenceNumber`.
    ///
    /// @param sequenceNumber the frame's sequence number
    /// @param payload the encoded command
    /// @return the record
    public static CommandLogRecord of(final long sequenceNumber, final byte[] payload) {
        CommandLogRecord record = new CommandLogRecord();
        System.arraycopy(payload, 0, record.prepare(sequenceNumber, payload.length), 0, payload.length);
        return record;
    }
}
