/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;

import org.jspecify.annotations.Nullable;

/// T-0210: the venue snapshot format — the complete matching state of every instrument of a
/// [MatchingInstruments] registry at one command sequence number, plus the bustable-fill index.
///
/// Layout (all integers big-endian as written by [SnapshotBuffer]):
///
/// | Field | |
/// |-------|-|
/// | magic `VSNP`, format version | int, int |
/// | sequence number | long — every instrument's state is as of this command |
/// | day state (T-0523): closed date, at a starting point, starting point, first close date | [DayState] |
/// | instrument count, then per instrument (ascending id): id, section | [InstrumentProcessor#writeSnapshot] |
/// | fill index present, fill index | [AdminCommandProcessor#writeFillIndex] |
/// | end marker | int |
///
/// The snapshot is taken on the matching thread between two commands, so it is consistent across
/// instruments; recovery restores it and replays the command log from `seqNo + 1`.
///
/// Thread safety: stateless; the registry must only be touched by its matching thread.
public final class VenueSnapshots {

    /// `VSNP`.
    static final int MAGIC = 0x5653_4E50;
    /// Format version. T-0271: 2 adds each indexed fill's instrument and accounts. T-0290 (ADR 046):
    /// 3 is the layout of 2 with every price at the scale of 10⁹; 1 and 2 (prices at 10⁴) are refused.
    /// T-0522 (ADR 057): 4 adds each book entry's session and each indexed fill's two sessions.
    /// T-0523 (ADR 061): 5 adds the shard's day state after the sequence number.
    static final int VERSION = 6; // T-0606: an order state's ClOrdID and ExecInst flags
    /// The oldest version read: 5. Version 4 has no day state, so a restored shard would close its
    /// dates again; it is refused, never misread.
    private static final int OLDEST_READ = 5;
    private static final int END = 0x0E4D_E4D0;

    private VenueSnapshots() {
    }

    /// Writes the venue snapshot of `instruments` (and `admin`'s fill index) into `out`.
    ///
    /// @param out the buffer (reset by the caller)
    /// @param seqNo the sequence number of the last command applied
    /// @param instruments the registry
    /// @param admin the admin processor holding the fill index, or `null`
    public static void write(final SnapshotBuffer out, final long seqNo, final MatchingInstruments instruments,
            final @Nullable AdminCommandProcessor admin) {
        out.putInt(MAGIC).putInt(VERSION).putLong(seqNo);
        instruments.day().write(out);
        InstrumentProcessor[] processors = instruments.all().clone();
        Arrays.sort(processors, (a, b) -> Integer.compare(a.instrumentId, b.instrumentId));
        out.putInt(processors.length);
        for (final InstrumentProcessor processor : processors) {
            out.putInt(processor.instrumentId);
            processor.writeSnapshot(out);
        }
        out.putBoolean(admin != null);
        if (admin != null) {
            admin.writeFillIndex(out);
        }
        out.putInt(END);
    }

    /// Returns the sequence number a snapshot was taken at, without restoring it.
    ///
    /// @param bytes the snapshot
    /// @return its sequence number
    public static long seqNo(final byte[] bytes) {
        SnapshotBuffer in = SnapshotBuffer.forReading(bytes, 0, bytes.length);
        readHeader(in);
        return in.getLong();
    }

    /// Restores a venue snapshot into a registry whose processors are all fresh.
    ///
    /// @param bytes the snapshot
    /// @param instruments the registry to restore into
    /// @param admin the admin processor to restore the fill index into, or `null`
    /// @return the snapshot's sequence number; replay the command log from the next one
    public static long restore(final byte[] bytes, final MatchingInstruments instruments,
            final @Nullable AdminCommandProcessor admin) {
        SnapshotBuffer in = SnapshotBuffer.forReading(bytes, 0, bytes.length);
        int version = readHeader(in);
        long seqNo = in.getLong();
        instruments.day().restore(in);
        int count = in.getInt();
        for (int i = 0; i < count; i++) {
            int instrumentId = in.getInt();
            InstrumentProcessor processor = instruments.getOrCreate(instrumentId);
            if (processor == null) {
                throw new IllegalStateException("Snapshot has instrument " + instrumentId
                        + ", which this venue cannot create");
            }
            processor.restoreSnapshot(in);
        }
        boolean hasFills = in.getBoolean();
        if (hasFills) {
            if (admin != null) {
                admin.restoreFillIndex(in, version);
            } else {
                new AdminCommandProcessor(MatchingInstruments.of(), null, 0, null).restoreFillIndex(in, version);
            }
        }
        if (in.getInt() != END) {
            throw new IllegalStateException("Venue snapshot is misaligned at its end");
        }
        instruments.restoredTo(seqNo);
        return seqNo;
    }

    private static int readHeader(final SnapshotBuffer in) {
        int magic = in.getInt();
        int version = in.getInt();
        if (magic != MAGIC) {
            throw new IllegalStateException("Not a venue snapshot (magic " + Integer.toHexString(magic) + ")");
        }
        if (version == OLDEST_READ - 1) {
            throw new IllegalStateException("Venue snapshot version " + version + " has no business date"
                    + " (T-0523, ADR 061). Start without it, and without the command and event logs beside it,"
                    + " which carry no format version and are of the same older release: move or delete the"
                    + " snapshot, command log and event log directories.");
        }
        if (version == OLDEST_READ - 2) {
            throw new IllegalStateException("Venue snapshot version " + version + " has no sessions in its book"
                    + " entries (T-0522, ADR 057). Start without it: move or delete the snapshot directory.");
        }
        if (version >= 1 && version < OLDEST_READ) {
            throw new IllegalStateException("Venue snapshot version " + version + " holds prices at 4 decimals;"
                    + " the venue now holds them to 9 (ADR 046) and would misread it. Start without it: move or"
                    + " delete the snapshot directory (T-0290).");
        }
        if (version < 1 || version > VERSION) {
            throw new IllegalStateException("Unsupported venue snapshot version " + version);
        }
        return version;
    }
}
