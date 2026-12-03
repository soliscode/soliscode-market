/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32C;
import java.util.zip.CheckedInputStream;
import java.util.zip.CheckedOutputStream;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.aggregation.AggregationException.Reason;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

/// T-0539 (ADR 055, section 7) — a checkpoint's file: one state of a replica, whole.
///
/// Layout, big-endian: a mark (8 bytes), the format version (int), the file's whole length (long);
/// the heading: the shard count (int) and for each shard whether it has a place (byte) and the
/// place (the log's first incarnation, the record's incarnation and command number as longs, its
/// count as an int, its number and its log position as longs), then the shards that the state is
/// incomplete from (a count, then a shard and a record number each); then the instruments marked
/// as moved (a count, then a shard and an instrument each); then the records (a count as a long,
/// then each record, in the order of its name); and last a CRC-32C of every byte before it.
///
/// A state has one file, byte for byte: nothing in it depends on when, by which replica or from
/// which member it was made. The format version also covers the client block's version, the
/// output record's format and the price scale: a release that changes one of them raises it.
///
/// A file whose mark, version, length or checksum is wrong is refused whole, before a record of it
/// is read. Thread safety: static methods over a file; the caller keeps writers apart.
public final class CheckpointFile {

    /// The format that this release writes and reads.
    public static final int FORMAT_VERSION = 1;

    private static final long MARK = 0x4D4B_5441_4747_5243L; // "MKTAGGRC"
    private static final int PREFIX_LENGTH = Long.BYTES + Integer.BYTES + Long.BYTES;
    private static final int PLACE_LENGTH = 5 * Long.BYTES + 2 * Integer.BYTES;
    private static final int RECORD_FIXED_LENGTH = 7 * Long.BYTES + 5 * Integer.BYTES + 1 + 3 * Short.BYTES;
    private static final int SUSPENDED = 1;
    private static final int REPLACED = 2;
    private static final int BUFFER = 1 << 16;

    private CheckpointFile() {
    }

    /// What a checkpoint says of itself before its records: where it has read to, and whether it is
    /// incomplete.
    ///
    /// @param places for each shard, the place of the last record applied, or `null`
    /// @param incompleteFrom the shards that the state is incomplete from, each with its first
    ///        record's number
    public record Heading(List<@Nullable Place> places, Map<Integer, Long> incompleteFrom) {

        /// How far on the checkpoint is: the sum of its shards' record numbers.
        ///
        /// @return the sum
        public long progress() {
            long sum = 0;
            for (final Place place : places) {
                sum += place == null ? 0 : place.recordNumber();
            }
            return sum;
        }
    }

    /// Writes a state to a file and forces it to disk.
    ///
    /// @param records the state
    /// @param file the file to write; replaced if it is there
    /// @throws UncheckedIOException if the file cannot be written
    public static void write(final OrderRecords records, final Path file) {
        long length = length(records);
        CRC32C checksum = new CRC32C();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            OutputStream raw = new BufferedOutputStream(Channels.newOutputStream(channel), BUFFER);
            DataOutputStream out = new DataOutputStream(new CheckedOutputStream(raw, checksum));
            out.writeLong(MARK);
            out.writeInt(FORMAT_VERSION);
            out.writeLong(length);
            writeHeading(records, out);
            out.writeInt(records.moved().size());
            for (final OrderRecords.Moved moved : records.moved()) {
                out.writeInt(moved.shard());
                out.writeInt(moved.instrumentId());
            }
            out.writeLong(records.size());
            for (final OrderRecord record : records.all()) {
                writeRecord(record, out);
            }
            out.flush();
            new DataOutputStream(raw).writeInt((int) checksum.getValue());
            raw.flush();
            channel.force(true);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot write checkpoint " + file, e);
        }
    }

    private static void writeHeading(final OrderRecords records, final DataOutputStream out) throws IOException {
        out.writeInt(records.shardCount());
        for (int shard = 0; shard < records.shardCount(); shard++) {
            Place place = records.place(shard);
            out.writeByte(place == null ? 0 : 1);
            if (place != null) {
                out.writeLong(place.firstIncarnation());
                out.writeLong(place.incarnation());
                out.writeInt(place.shard());
                out.writeLong(place.commandNumber());
                out.writeInt(place.count());
                out.writeLong(place.recordNumber());
                out.writeLong(place.logPosition());
            }
        }
        out.writeInt(records.incomplete().size());
        for (final Map.Entry<Integer, Long> from : records.incomplete().entrySet()) {
            out.writeInt(from.getKey());
            out.writeLong(from.getValue());
        }
    }

    private static void writeRecord(final OrderRecord record, final DataOutputStream out) throws IOException {
        OrderRecord.Origin origin = record.origin();
        out.writeInt(origin.shard());
        out.writeLong(origin.firstRecordNumber());
        out.writeLong(origin.incarnation());
        out.writeLong(origin.commandNumber());
        out.writeInt(origin.count());
        out.writeLong(origin.logPosition());
        out.writeLong(origin.orderId());
        out.writeInt(origin.instrumentId());
        out.writeInt(origin.producerId());
        out.writeInt(origin.producerEpoch());
        out.writeByte((record.suspended() ? SUSPENDED : 0) | (record.replaced() ? REPLACED : 0));
        out.writeLong(record.openQuantity());
        out.writeLong(record.doneQuantity());
        writeBytes(text(record.senderCompId()), out);
        writeBytes(text(record.clOrdId()), out);
        writeBytes(record.blockBytes(), out);
    }

    private static void writeBytes(final byte[] bytes, final DataOutputStream out) throws IOException {
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    /// A text's bytes: one for each character, as the client block has its texts.
    private static byte[] text(final String value) {
        return value.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static long length(final OrderRecords records) {
        long length = PREFIX_LENGTH + Integer.BYTES;
        for (int shard = 0; shard < records.shardCount(); shard++) {
            length += 1 + (records.place(shard) == null ? 0 : PLACE_LENGTH);
        }
        length += Integer.BYTES + (long) records.incomplete().size() * (Integer.BYTES + Long.BYTES);
        length += Integer.BYTES + (long) records.moved().size() * 2 * Integer.BYTES;
        length += Long.BYTES;
        for (final OrderRecord record : records.all()) {
            length += RECORD_FIXED_LENGTH + text(record.senderCompId()).length + text(record.clOrdId()).length
                    + record.blockBytes().length;
        }
        return length + Integer.BYTES;
    }

    /// Checks a file's mark, version, length and checksum, and reads nothing else from it.
    ///
    /// @param file the checkpoint
    /// @throws AggregationException if the file is refused; the message names it and what is wrong
    public static void check(final Path file) {
        try {
            long size = Files.size(file);
            if (size < PREFIX_LENGTH + Integer.BYTES) {
                throw refused(file, "it is " + size + " bytes, shorter than a checkpoint's start");
            }
            CRC32C checksum = new CRC32C();
            try (InputStream raw = new BufferedInputStream(Files.newInputStream(file), BUFFER)) {
                DataInputStream in = new DataInputStream(new CheckedInputStream(raw, checksum));
                checkPrefix(file, in, size);
                long left = size - PREFIX_LENGTH - Integer.BYTES;
                byte[] buffer = new byte[BUFFER];
                while (left > 0) {
                    int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                    if (read < 0) {
                        throw refused(file, "it ends before its length");
                    }
                    left -= read;
                }
                int expected = (int) checksum.getValue();
                int found = new DataInputStream(raw).readInt();
                if (found != expected) {
                    throw refused(file, "its checksum is " + Integer.toHexString(found) + " and its bytes give "
                            + Integer.toHexString(expected));
                }
            }
        } catch (final EOFException e) {
            throw refused(file, "it ends before its length");
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read checkpoint " + file, e);
        }
    }

    private static void checkPrefix(final Path file, final DataInputStream in, final long size) throws IOException {
        long mark = in.readLong();
        if (mark != MARK) {
            throw refused(file, "it does not start with a checkpoint's mark");
        }
        int version = in.readInt();
        if (version != FORMAT_VERSION) {
            throw refused(file, "it is of format version " + version + "; this release reads version "
                    + FORMAT_VERSION);
        }
        long length = in.readLong();
        if (length != size) {
            throw refused(file, "it says that it is " + length + " bytes and is " + size);
        }
    }

    /// Reads a checkpoint's heading, after checking the whole file.
    ///
    /// @param file the checkpoint
    /// @return its heading
    /// @throws AggregationException if the file is refused
    public static Heading heading(final Path file) {
        check(file);
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), BUFFER))) {
            in.skipNBytes(PREFIX_LENGTH);
            return readHeading(in);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read checkpoint " + file, e);
        }
    }

    private static Heading readHeading(final DataInputStream in) throws IOException {
        int shards = in.readInt();
        List<@Nullable Place> places = new ArrayList<>(shards);
        for (int shard = 0; shard < shards; shard++) {
            if (in.readByte() == 0) {
                places.add(null);
                continue;
            }
            long firstIncarnation = in.readLong();
            long incarnation = in.readLong();
            int recordShard = in.readInt();
            long commandNumber = in.readLong();
            int count = in.readInt();
            long recordNumber = in.readLong();
            places.add(new Place(firstIncarnation, incarnation, recordShard, commandNumber, count, recordNumber,
                    in.readLong()));
        }
        Map<Integer, Long> incomplete = new TreeMap<>();
        int marks = in.readInt();
        for (int mark = 0; mark < marks; mark++) {
            int shard = in.readInt();
            incomplete.put(shard, in.readLong());
        }
        return new Heading(places, incomplete);
    }

    /// The bytes of a checkpoint's start, through its heading: what a peer is sent to choose by.
    ///
    /// @param file the checkpoint
    /// @return the bytes
    /// @throws AggregationException if the file is refused
    public static byte[] headingBytes(final Path file) {
        check(file);
        try (CountingInput counted = new CountingInput(new BufferedInputStream(Files.newInputStream(file), BUFFER));
                DataInputStream in = new DataInputStream(counted)) {
            in.skipNBytes(PREFIX_LENGTH);
            readHeading(in);
            int length = (int) counted.count + PREFIX_LENGTH;
            try (InputStream again = Files.newInputStream(file)) {
                return again.readNBytes(length);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read checkpoint " + file, e);
        }
    }

    /// Reads a heading from the bytes of a checkpoint's start, as [#headingBytes] gives them.
    ///
    /// @param bytes the bytes
    /// @return the heading, or `null` if the bytes are not the start of a checkpoint of this format
    public static @Nullable Heading parseHeading(final byte[] bytes) {
        try (DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(bytes))) {
            if (in.readLong() != MARK || in.readInt() != FORMAT_VERSION) {
                return null;
            }
            in.readLong();
            return readHeading(in);
        } catch (final IOException e) {
            return null;
        }
    }

    /// Counts the bytes read after it was made, skips excluded.
    private static final class CountingInput extends java.io.FilterInputStream {
        private long count;

        CountingInput(final InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            count += value < 0 ? 0 : 1;
            return value;
        }

        @Override
        public int read(final byte[] target, final int offset, final int length) throws IOException {
            int read = super.read(target, offset, length);
            count += Math.max(read, 0);
            return read;
        }

        @Override
        public long skip(final long n) throws IOException {
            return super.skip(n);
        }
    }

    /// Reads a checkpoint, after checking the whole file.
    ///
    /// @param file the checkpoint
    /// @param shardCount how many shards the replica is set to read: at least the checkpoint's
    /// @return the state that the checkpoint holds; a shard that the checkpoint does not have has
    ///         no place
    /// @throws AggregationException if the file is refused, or has more shards than `shardCount`
    public static OrderRecords read(final Path file, final int shardCount) {
        check(file);
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), BUFFER))) {
            in.skipNBytes(PREFIX_LENGTH);
            Heading heading = readHeading(in);
            if (heading.places().size() > shardCount) {
                throw new AggregationException(Reason.CHECKPOINT_MISFIT, "checkpoint " + file + " has "
                        + heading.places().size() + " shards, and the replica is set to read " + shardCount);
            }
            OrderRecords records = new OrderRecords(shardCount);
            for (int shard = 0; shard < heading.places().size(); shard++) {
                Place place = heading.places().get(shard);
                if (place != null) {
                    records.applied(shard, place);
                }
            }
            heading.incompleteFrom().forEach(records::incompleteFrom);
            int moved = in.readInt();
            for (int i = 0; i < moved; i++) {
                int shard = in.readInt();
                records.restoreMoved(new OrderRecords.Moved(shard, in.readInt()));
            }
            long count = in.readLong();
            for (long i = 0; i < count; i++) {
                records.restore(readRecord(in));
            }
            return records;
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read checkpoint " + file, e);
        }
    }

    private static OrderRecord readRecord(final DataInputStream in) throws IOException {
        int shard = in.readInt();
        long firstRecordNumber = in.readLong();
        long incarnation = in.readLong();
        long commandNumber = in.readLong();
        int count = in.readInt();
        long logPosition = in.readLong();
        long orderId = in.readLong();
        int instrumentId = in.readInt();
        int producerId = in.readInt();
        int producerEpoch = in.readInt();
        int flags = in.readByte();
        long open = in.readLong();
        long done = in.readLong();
        String sender = new String(readBytes(in), StandardCharsets.ISO_8859_1);
        String clOrdId = new String(readBytes(in), StandardCharsets.ISO_8859_1);
        OrderRecord record = new OrderRecord(new OrderRecord.Origin(shard, firstRecordNumber, incarnation,
                commandNumber, count, logPosition, orderId, instrumentId, producerId, producerEpoch), sender, clOrdId,
                readBytes(in), (flags & SUSPENDED) != 0, open);
        record.restore(done, (flags & REPLACED) != 0);
        return record;
    }

    private static byte[] readBytes(final DataInputStream in) throws IOException {
        byte[] bytes = new byte[in.readUnsignedShort()];
        in.readFully(bytes);
        return bytes;
    }

    private static AggregationException refused(final Path file, final String what) {
        return new AggregationException(Reason.CHECKPOINT_REFUSED, "checkpoint " + file + " is refused: " + what);
    }
}
