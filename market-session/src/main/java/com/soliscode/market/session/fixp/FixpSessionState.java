/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.VarHandle;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.agrona.IoUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/// A configured session's FIXP state (Feature 042 design §3.1, §3.3; tech design decision 11): its
/// current FIXP session id and status, the session ids used in the trading day (FXS-5), the inbound
/// numbers `nextExpected` and `highestAccepted` (SEQ-3) and the keepalive accepted at the last
/// Establish. The outbound numbers and the journal positions are the store's ([FixpMessageStore]).
///
/// In memory for Topology A ([#inMemory]); in a small mapped file for B and C ([#open],
/// [FixpFiles#state]), so that a restart keeps it (RTX-6).
///
/// [#begin] starts a new FIXP session in an order that a process stopping part way leaves safe:
/// the old id joins the used ids first, then the status falls to [Status#NONE], then the numbers and
/// the new id are set, and only then the status rises to [Status#NEGOTIATED]. Stopped part way, the
/// configured session has no FIXP session and its client negotiates again; the new id, never
/// answered, was not taken. Each step that a later one must not pass is an ordered write followed
/// by a store-store fence.
///
/// After [#close] a mapped state's buffer is detached (empty), so a call throws
/// `IndexOutOfBoundsException` rather than reading memory given back.
///
/// Thread safety: none; the acceptor's thread (the order-entry library poller's) makes every call.
public final class FixpSessionState implements AutoCloseable {

    /// The most session ids one trading day takes, the current one apart.
    public static final int MAX_USED_IDS = 1024;

    static final int MAGIC = 0x46_58_53_54; // "FXST"
    static final int VERSION = 1;
    static final int MAGIC_OFFSET = 0;
    static final int VERSION_OFFSET = 4;
    static final int STATUS_OFFSET = 8;
    static final int SESSION_ID_HIGH_OFFSET = 16;
    static final int SESSION_ID_LOW_OFFSET = 24;
    static final int NEXT_EXPECTED_OFFSET = 32;
    static final int HIGHEST_ACCEPTED_OFFSET = 40;
    static final int KEEPALIVE_OFFSET = 48;
    static final int USED_COUNT_OFFSET = 56;
    static final int USED_IDS_OFFSET = 64;
    static final int LENGTH = USED_IDS_OFFSET + MAX_USED_IDS * 2 * Long.BYTES;

    private final UnsafeBuffer buffer;
    private final @Nullable MappedByteBuffer map;
    private boolean closed;

    private FixpSessionState(final UnsafeBuffer bufferArg, final @Nullable MappedByteBuffer mapArg) {
        this.buffer = bufferArg;
        this.map = mapArg;
    }

    /// Creates a state in memory, with no FIXP session.
    ///
    /// @return the state
    public static FixpSessionState inMemory() {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[LENGTH]);
        format(buffer);
        return new FixpSessionState(buffer, null);
    }

    /// Opens a configured session's state file, creating it, with no FIXP session, if it is absent or
    /// empty.
    ///
    /// @param file the file
    /// @return the state
    /// @throws IllegalStateException if the file is not a state of this version
    /// @throws UncheckedIOException if the file cannot be opened or mapped
    public static FixpSessionState open(final Path file) {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                    StandardOpenOption.WRITE)) {
                MappedByteBuffer map = channel.map(FileChannel.MapMode.READ_WRITE, 0, LENGTH);
                UnsafeBuffer buffer = new UnsafeBuffer(map);
                if (buffer.getInt(MAGIC_OFFSET) == 0) {
                    format(buffer);
                } else if (buffer.getInt(MAGIC_OFFSET) != MAGIC || buffer.getInt(VERSION_OFFSET) != VERSION) {
                    IoUtil.unmap(map);
                    throw new IllegalStateException("FIXP state " + file + " is not a state of version " + VERSION);
                }
                return new FixpSessionState(buffer, map);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("FIXP: cannot open the state " + file, e);
        }
    }

    private static void format(final UnsafeBuffer buffer) {
        buffer.setMemory(0, LENGTH, (byte) 0);
        buffer.putInt(VERSION_OFFSET, VERSION);
        buffer.putInt(STATUS_OFFSET, Status.NONE.code());
        buffer.putInt(MAGIC_OFFSET, MAGIC);
    }

    /// Returns the configured session's FIXP status.
    ///
    /// @return the status
    public Status status() {
        return Status.of(buffer.getIntVolatile(STATUS_OFFSET));
    }

    /// Sets the configured session's FIXP status.
    ///
    /// @param status the status
    public void status(final Status status) {
        buffer.putIntOrdered(STATUS_OFFSET, status.code());
    }

    /// Returns the current FIXP session id's high 64 bits; 0 with none.
    ///
    /// @return the bits
    public long sessionIdHigh() {
        return buffer.getLong(SESSION_ID_HIGH_OFFSET);
    }

    /// Returns the current FIXP session id's low 64 bits; 0 with none.
    ///
    /// @return the bits
    public long sessionIdLow() {
        return buffer.getLong(SESSION_ID_LOW_OFFSET);
    }

    /// Returns whether a session id is the current one or one used before in the trading day.
    ///
    /// @param sessionIdHigh the id's high 64 bits
    /// @param sessionIdLow the id's low 64 bits
    /// @return whether it is
    public boolean isUsed(final long sessionIdHigh, final long sessionIdLow) {
        if (status() != Status.NONE && sessionIdHigh == sessionIdHigh() && sessionIdLow == sessionIdLow()) {
            return true;
        }
        int count = usedCount();
        for (int i = 0; i < count; i++) {
            int at = USED_IDS_OFFSET + i * 2 * Long.BYTES;
            if (buffer.getLong(at) == sessionIdHigh && buffer.getLong(at + Long.BYTES) == sessionIdLow) {
                return true;
            }
        }
        return false;
    }

    /// Returns how many session ids the trading day has used, the current one apart.
    ///
    /// @return the count
    public int usedCount() {
        return buffer.getInt(USED_COUNT_OFFSET);
    }

    /// Returns whether [#begin] has no room left to record the current id as used.
    ///
    /// @return whether the used ids are full
    public boolean usedIdsFull() {
        return status() != Status.NONE && usedCount() == MAX_USED_IDS;
    }

    /// Starts a new FIXP session: the current one, if any, joins the used ids; the new one is
    /// negotiated, its inbound numbers from 1 and its keepalive unset.
    ///
    /// @param sessionIdHigh the new id's high 64 bits
    /// @param sessionIdLow the new id's low 64 bits
    /// @throws IllegalStateException if the used ids are full ([#usedIdsFull])
    public void begin(final long sessionIdHigh, final long sessionIdLow) {
        if (status() != Status.NONE) {
            int count = usedCount();
            if (count == MAX_USED_IDS) {
                throw new IllegalStateException("FIXP: the trading day's " + MAX_USED_IDS + " session ids are used");
            }
            int at = USED_IDS_OFFSET + count * 2 * Long.BYTES;
            buffer.putLong(at, sessionIdHigh());
            buffer.putLong(at + Long.BYTES, sessionIdLow());
            buffer.putIntOrdered(USED_COUNT_OFFSET, count + 1);
            VarHandle.storeStoreFence();
            status(Status.NONE);
            VarHandle.storeStoreFence();
        }
        buffer.putLong(NEXT_EXPECTED_OFFSET, 1L);
        buffer.putLong(HIGHEST_ACCEPTED_OFFSET, 0L);
        buffer.putLong(KEEPALIVE_OFFSET, 0L);
        buffer.putLong(SESSION_ID_HIGH_OFFSET, sessionIdHigh);
        buffer.putLong(SESSION_ID_LOW_OFFSET, sessionIdLow);
        status(Status.NEGOTIATED);
    }

    /// The end-of-day cut (design §3.5): forgets the trading day's used ids. The current FIXP session
    /// carries on.
    public void clearUsedIds() {
        buffer.putIntOrdered(USED_COUNT_OFFSET, 0);
    }

    /// Returns the number the next client application message takes.
    ///
    /// @return the number
    public long nextExpected() {
        return buffer.getLong(NEXT_EXPECTED_OFFSET);
    }

    /// Sets the number the next client application message takes.
    ///
    /// @param seqNo the number
    public void nextExpected(final long seqNo) {
        buffer.putLong(NEXT_EXPECTED_OFFSET, seqNo);
    }

    /// Returns the highest client number applied or rejected (design §3.3: the persisted one never
    /// counts a number only queued).
    ///
    /// @return the number, 0 with none
    public long highestAccepted() {
        return buffer.getLong(HIGHEST_ACCEPTED_OFFSET);
    }

    /// Sets the highest client number applied or rejected.
    ///
    /// @param seqNo the number
    public void highestAccepted(final long seqNo) {
        buffer.putLong(HIGHEST_ACCEPTED_OFFSET, seqNo);
    }

    /// Returns the keepalive interval accepted at the last Establish.
    ///
    /// @return the interval in milliseconds, 0 before any
    public long keepaliveMillis() {
        return buffer.getLong(KEEPALIVE_OFFSET);
    }

    /// Sets the keepalive interval accepted at an Establish.
    ///
    /// @param millis the interval in milliseconds
    public void keepaliveMillis(final long millis) {
        buffer.putLong(KEEPALIVE_OFFSET, millis);
    }

    /// Forces a mapped state's page to disk and unmaps it, even if forcing fails. The state is not
    /// used after (a call throws); a second close changes nothing. An in-memory state stays usable.
    @Override
    public void close() {
        MappedByteBuffer mapped = map;
        if (closed || mapped == null) {
            return;
        }
        closed = true;
        buffer.wrap(new byte[0]);
        try {
            mapped.force();
        } finally {
            IoUtil.unmap(mapped);
        }
    }

    /// A configured session's FIXP status. The state of a connection (connected, established,
    /// finishing) is the acceptor's and is not kept.
    public enum Status {
        /// No FIXP session: the client negotiates before it establishes.
        NONE(0),
        /// A FIXP session negotiated, which a connection can establish.
        NEGOTIATED(1),
        /// A FIXP session ended by a graceful finish: an Establish for it is unnegotiated, and the
        /// client negotiates a new one.
        FINALIZED(2);

        private final int code;

        Status(final int codeArg) {
            this.code = codeArg;
        }

        /// Returns the code the state file keeps.
        ///
        /// @return the code
        int code() {
            return code;
        }

        static Status of(final int code) {
            return switch (code) {
                case 0 -> NONE;
                case 1 -> NEGOTIATED;
                case 2 -> FINALIZED;
                default -> throw new IllegalStateException("FIXP state status " + code + " is not known");
            };
        }
    }
}
