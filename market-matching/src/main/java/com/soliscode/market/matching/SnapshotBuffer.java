/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/// T-0210: a growable byte buffer with a cursor, used to write a venue snapshot on the matching
/// thread and to read one back during recovery.
///
/// Writing appends at [#position]; reading starts at 0 over a wrapped byte array. In **canonical**
/// mode, values derived from the local clock (`System.nanoTime` timestamps) are written as 0, so
/// that two snapshots of the same logical state compare equal byte for byte (see
/// `VenueSnapshotEquivalenceTest`); production snapshots are written non-canonical.
///
/// Thread safety: NOT thread-safe; one owner at a time.
public final class SnapshotBuffer {

    private static final int INITIAL_CAPACITY = 64 * 1024;

    private final ExpandableArrayBuffer writeBuffer;
    private final UnsafeBuffer readBuffer = new UnsafeBuffer(new byte[0]);
    private final boolean reading;
    private boolean canonical;
    private int position;
    private int limit;

    private SnapshotBuffer(final boolean readingArg, final ExpandableArrayBuffer bufferArg) {
        this.reading = readingArg;
        this.writeBuffer = bufferArg;
    }

    /// Returns a buffer to write into.
    ///
    /// @return an empty writable buffer
    public static SnapshotBuffer forWriting() {
        return new SnapshotBuffer(false, new ExpandableArrayBuffer(INITIAL_CAPACITY));
    }

    /// Returns a buffer reading `length` bytes of `bytes` from `offset`.
    ///
    /// @param bytes the snapshot bytes
    /// @param offset where the snapshot starts
    /// @param length how many bytes to read
    /// @return a readable buffer positioned at 0
    public static SnapshotBuffer forReading(final byte[] bytes, final int offset, final int length) {
        SnapshotBuffer buffer = new SnapshotBuffer(true, new ExpandableArrayBuffer(0));
        buffer.readBuffer.wrap(bytes, offset, length);
        buffer.limit = length;
        return buffer;
    }

    /// Clears a writable buffer for reuse.
    ///
    /// @param canonicalArg whether clock-derived values are written as 0
    /// @return this buffer
    public SnapshotBuffer reset(final boolean canonicalArg) {
        this.canonical = canonicalArg;
        this.position = 0;
        return this;
    }

    /// Whether clock-derived values are written as 0.
    ///
    /// @return `true` in canonical mode
    public boolean canonical() {
        return canonical;
    }

    /// Returns the cursor: bytes written so far, or bytes read so far.
    ///
    /// @return the cursor
    public int position() {
        return position;
    }

    /// Whether unread bytes remain.
    ///
    /// @return `true` if more can be read
    public boolean hasRemaining() {
        return position < limit;
    }

    /// Copies the written bytes out.
    ///
    /// @return a new array of [#position] bytes
    public byte[] toByteArray() {
        byte[] bytes = new byte[position];
        writeBuffer.getBytes(0, bytes);
        return bytes;
    }

    /// Appends an int.
    ///
    /// @param value the value
    /// @return this buffer
    public SnapshotBuffer putInt(final int value) {
        writeBuffer.putInt(position, value);
        position += Integer.BYTES;
        return this;
    }

    /// Appends a long.
    ///
    /// @param value the value
    /// @return this buffer
    public SnapshotBuffer putLong(final long value) {
        writeBuffer.putLong(position, value);
        position += Long.BYTES;
        return this;
    }

    /// Appends a clock-derived long: the value, or 0 in canonical mode.
    ///
    /// @param value the value
    /// @return this buffer
    public SnapshotBuffer putTime(final long value) {
        return putLong(canonical ? 0L : value);
    }

    /// Appends a boolean as one int.
    ///
    /// @param value the value
    /// @return this buffer
    public SnapshotBuffer putBoolean(final boolean value) {
        return putInt(value ? 1 : 0);
    }

    /// Appends bytes as they are (their length is the caller's to write).
    ///
    /// @param bytes the bytes
    /// @return this buffer
    public SnapshotBuffer putBytes(final byte[] bytes) {
        writeBuffer.putBytes(position, bytes);
        position += bytes.length;
        return this;
    }

    /// Reads `into.length` bytes written by [#putBytes].
    ///
    /// @param into filled with the bytes
    public void getBytes(final byte[] into) {
        checkReadable(into.length);
        readBuffer.getBytes(position, into);
        position += into.length;
    }

    /// Reads an int.
    ///
    /// @return the value
    public int getInt() {
        checkReadable(Integer.BYTES);
        int value = readBuffer.getInt(position);
        position += Integer.BYTES;
        return value;
    }

    /// Reads a long.
    ///
    /// @return the value
    public long getLong() {
        checkReadable(Long.BYTES);
        long value = readBuffer.getLong(position);
        position += Long.BYTES;
        return value;
    }

    /// Reads a boolean written by [#putBoolean].
    ///
    /// @return the value
    public boolean getBoolean() {
        return getInt() != 0;
    }

    private void checkReadable(final int bytes) {
        if (!reading) {
            throw new IllegalStateException("Snapshot buffer is open for writing");
        }
        if (position + bytes > limit) {
            throw new IllegalStateException("Snapshot truncated at byte " + position);
        }
    }
}
