/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd.admin;

import java.util.Arrays;
import java.util.Objects;

/// Mutable admin-event payload pooled per plugin proxy.
///
/// Allocation-free: the producing thread polls a pre-allocated instance from
/// [AdminEventPool], populates the fields with primitive writes (plus one
/// `System.arraycopy` for the exception message), and offers it to
/// [AdminEventQueue]. The consuming thread reads the fields, publishes the event,
/// and returns the record to the pool via [#reset()].
///
/// `messageBytes` is a pre-allocated scratch buffer. `messageLength` records how many
/// bytes are populated for the current event; the buffer's `length` is the maximum
/// retainable payload (default 512 bytes per OBS-2).
public final class AdminEvent {

    /// Maximum bytes retained for an exception message payload.
    public static final int MAX_MESSAGE_BYTES = 512;

    private String formatId;
    private int schemaVersion;
    private long errorCount;
    private String lastExceptionType;
    private final byte[] messageBytes;
    private int messageLength;
    private String lastEventType;
    private int lastInstrumentId;
    private long timestampNanos;

    /// Creates an empty event with its scratch message buffer pre-allocated.
    public AdminEvent() {
        this.formatId = "";
        this.schemaVersion = 0;
        this.errorCount = 0L;
        this.lastExceptionType = "";
        this.messageBytes = new byte[MAX_MESSAGE_BYTES];
        this.messageLength = 0;
        this.lastEventType = "";
        this.lastInstrumentId = -1;
        this.timestampNanos = 0L;
    }

    /// Populates this event with the given values. Mutates in place; safe only on
    /// the producing thread.
    ///
    /// @param formatIdValue          plugin format identifier
    /// @param schemaVersionValue     plugin schema version
    /// @param errorCountValue        consecutive failure count crossing the threshold
    /// @param lastExceptionTypeValue exception class name
    /// @param lastExceptionMessage   exception message bytes (UTF-8); truncated at
    ///                                `MAX_MESSAGE_BYTES`
    /// @param lastExceptionMessageLength number of bytes in `lastExceptionMessage`
    /// @param lastEventTypeValue     the SPI call name that failed
    /// @param lastInstrumentIdValue  instrument ID associated with the call, or `-1`
    /// @param timestampNanosValue    wall-clock nanos when the threshold was reached
    public void populate(
            final String formatIdValue,
            final int schemaVersionValue,
            final long errorCountValue,
            final String lastExceptionTypeValue,
            final byte[] lastExceptionMessage,
            final int lastExceptionMessageLength,
            final String lastEventTypeValue,
            final int lastInstrumentIdValue,
            final long timestampNanosValue) {
        this.formatId = Objects.requireNonNull(formatIdValue, "formatId");
        this.schemaVersion = schemaVersionValue;
        this.errorCount = errorCountValue;
        this.lastExceptionType = Objects.requireNonNull(lastExceptionTypeValue, "lastExceptionType");
        final int len = Math.min(lastExceptionMessageLength, MAX_MESSAGE_BYTES);
        System.arraycopy(lastExceptionMessage, 0, this.messageBytes, 0, len);
        this.messageLength = len;
        this.lastEventType = Objects.requireNonNull(lastEventTypeValue, "lastEventType");
        this.lastInstrumentId = lastInstrumentIdValue;
        this.timestampNanos = timestampNanosValue;
    }

    /// Clears this event's transient state so it may be returned to the pool.
    public void reset() {
        this.formatId = "";
        this.schemaVersion = 0;
        this.errorCount = 0L;
        this.lastExceptionType = "";
        Arrays.fill(this.messageBytes, 0, this.messageLength, (byte) 0);
        this.messageLength = 0;
        this.lastEventType = "";
        this.lastInstrumentId = -1;
        this.timestampNanos = 0L;
    }

    /// Returns the plugin format identifier.
    ///
    /// @return the plugin format identifier
    public String formatId() { return formatId; }

    /// Returns the plugin schema version.
    ///
    /// @return the plugin schema version
    public int schemaVersion() { return schemaVersion; }

    /// Returns the consecutive failure count that crossed the threshold.
    ///
    /// @return the error count
    public long errorCount() { return errorCount; }

    /// Returns the class name of the last exception observed.
    ///
    /// @return the last exception type name
    public String lastExceptionType() { return lastExceptionType; }

    /// Returns the internal byte buffer holding the exception message.
    /// Valid bytes are `[0, messageLength())`; callers MUST NOT mutate or retain
    /// the array past the consume window.
    ///
    /// @return the internal message buffer
    public byte[] messageBytes() { return messageBytes; }

    /// Returns the number of valid bytes in the message buffer.
    ///
    /// @return the message length in bytes
    public int messageLength() { return messageLength; }

    /// Returns the SPI call name that failed.
    ///
    /// @return the last event type
    public String lastEventType() { return lastEventType; }

    /// Returns the instrument ID associated with the failing call, or `-1`.
    ///
    /// @return the last instrument ID, or `-1` if none
    public int lastInstrumentId() { return lastInstrumentId; }

    /// Returns the wall-clock timestamp (nanos) when the threshold was reached.
    ///
    /// @return the event timestamp in nanoseconds
    public long timestampNanos() { return timestampNanos; }
}
