/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Venue-wide allocator that maps a FIX `senderCompID` (stable across
/// process restart) to a compact `int32 participantId` (also stable
/// across process restart). The participantId is the matching layer's
/// per-participant index key (`OrderManager.participantOrders`); it
/// decouples ownership from the volatile 16-bit `sessionId` so that
/// `CancelAll` does not over-cancel when two cross-process sessions
/// happen to share `sessionId_lower16` (T-0062 / ADR 023).
///
/// Persistence is a text append-only log at the configured path. Each
/// line is `<senderCompID>\t<participantId>\n` (compIDs are ASCII
/// alphanumeric per FIX, so the tab separator is unambiguous). On open
/// the file is read into a `Map<String, Integer>`; on `allocateOrGet`
/// for an unseen compID a new id is appended and `force(true)`-flushed
/// before the in-memory map is updated.
///
/// Thread safety: a private monitor serialises both the allocate-and-
/// persist path and reads of the in-memory map. Allocation rate is one
/// per FIX session logon — orders of magnitude below the order hot
/// path — so the monitor cost is irrelevant.
public final class ParticipantIdAllocator {

    private static final Logger LOG = LoggerFactory.getLogger(ParticipantIdAllocator.class);

    private final Path filePath;
    private final Map<String, Integer> compIdToParticipantId = new HashMap<>();
    private @Nullable FileChannel channel;
    private int nextId = 1;

    /// Creates an allocator backed by the given file path.
    ///
    /// @param filePathArg path to the append-only mapping file
    public ParticipantIdAllocator(final String filePathArg) {
        this.filePath = Paths.get(filePathArg);
    }

    /// Opens the mapping file and rebuilds the in-memory map from any
    /// previously-persisted entries. Must be called before
    /// [#allocateOrGet]. A missing or empty file is a fresh first
    /// boot — the map starts empty and `nextId` starts at 1.
    ///
    /// @throws IOException if the file cannot be opened or read
    public synchronized void open() throws IOException {
        if (Files.exists(filePath)) {
            for (final String line : Files.readAllLines(filePath, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                int tab = line.indexOf('\t');
                if (tab < 0) {
                    LOG.warn("Skipping malformed ParticipantIdAllocator line: {}", line);
                    continue;
                }
                String compId = line.substring(0, tab);
                int id;
                try {
                    id = Integer.parseInt(line.substring(tab + 1));
                } catch (final NumberFormatException e) {
                    LOG.warn("Skipping malformed ParticipantIdAllocator id on line: {}", line);
                    continue;
                }
                if (id <= 0) {
                    LOG.warn("Skipping non-positive id on line: {}", line);
                    continue;
                }
                compIdToParticipantId.put(compId, id);
                if (id >= nextId) {
                    nextId = id + 1;
                }
            }
        }
        channel = FileChannel.open(filePath,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND,
                StandardOpenOption.CREATE);
    }

    /// Returns the `participantId` for the given `senderCompID`,
    /// allocating a new one (and persisting it) if this is the first
    /// time the compID has been seen.
    ///
    /// @param senderCompID the FIX SenderCompID
    /// @return the stable `participantId` associated with the compID
    /// @throws ParticipantIdAllocatorFsyncException if persisting a
    ///         newly-allocated mapping fails (the venue must terminate
    ///         to avoid issuing a non-durable participantId)
    public synchronized int allocateOrGet(final String senderCompID) {
        Integer existing = compIdToParticipantId.get(senderCompID);
        if (existing != null) {
            return existing;
        }
        int allocated = nextId;
        appendMapping(senderCompID, allocated);
        compIdToParticipantId.put(senderCompID, allocated);
        nextId = allocated + 1;
        return allocated;
    }

    /// ADR 048 (T-0306): the CompID a participant id was allocated to.
    ///
    /// @param participantId the id
    /// @return the CompID, or `null` if no CompID has it
    public synchronized @Nullable String compIdOf(final int participantId) {
        for (final Map.Entry<String, Integer> e : compIdToParticipantId.entrySet()) {
            if (e.getValue() == participantId) {
                return e.getKey();
            }
        }
        return null;
    }

    private void appendMapping(final String senderCompID, final int id) {
        FileChannel ch = channel;
        if (ch == null) {
            throw new ParticipantIdAllocatorFsyncException(
                    "ParticipantIdAllocator not open", null);
        }
        if (senderCompID.indexOf('\t') >= 0 || senderCompID.indexOf('\n') >= 0) {
            throw new IllegalArgumentException(
                    "senderCompID must not contain tab or newline: '" + senderCompID + "'");
        }
        byte[] line = (senderCompID + '\t' + id + '\n').getBytes(StandardCharsets.UTF_8);
        try {
            ByteBuffer buf = ByteBuffer.wrap(line);
            while (buf.hasRemaining()) {
                ch.write(buf);
            }
            ch.force(true);
        } catch (final IOException e) {
            throw new ParticipantIdAllocatorFsyncException(
                    "Failed to persist participantId mapping for " + senderCompID, e);
        }
    }

    /// Closes the underlying file channel.
    public synchronized void close() {
        FileChannel ch = channel;
        channel = null;
        if (ch != null) {
            try {
                ch.close();
            } catch (final IOException e) {
                LOG.warn("Failed to close ParticipantIdAllocator file channel", e);
            }
        }
    }

    /// Test helper — returns a snapshot of the current mappings.
    ///
    /// @return defensive copy of the in-memory map
    synchronized Map<String, Integer> snapshot() {
        return new HashMap<>(compIdToParticipantId);
    }

    /// Test helper — returns the file lines for direct verification.
    ///
    /// @return the persisted lines, or empty list if the file does not exist
    /// @throws IOException on read failure
    List<String> persistedLines() throws IOException {
        if (!Files.exists(filePath)) {
            return List.of();
        }
        return Files.readAllLines(filePath, StandardCharsets.UTF_8);
    }

    /// Thrown when persisting a participantId mapping fails. The
    /// session process must terminate to avoid issuing a participantId
    /// whose mapping has not been durably recorded.
    public static final class ParticipantIdAllocatorFsyncException extends RuntimeException {
        /// Creates an exception with the given message and cause.
        ///
        /// @param message the detail message
        /// @param cause the underlying I/O failure (or `null` when raised
        ///              before the channel was opened)
        public ParticipantIdAllocatorFsyncException(final String message, final @Nullable Throwable cause) {
            super(message, cause);
        }
    }
}
