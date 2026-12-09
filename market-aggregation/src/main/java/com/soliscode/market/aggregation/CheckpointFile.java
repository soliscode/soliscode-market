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
import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

/// T-0539 (ADR 055, section 7) — a checkpoint's file: one state of a replica, whole.
///
/// Layout, big-endian: a mark (8 bytes), the format version (int), the file's whole length (long);
/// the heading: the shard count (int) and for each shard whether it has a place (byte) and the
/// place (the log's first incarnation, the record's incarnation and command number as longs, its
/// count as an int, its number and its log position as longs), then the shards that the state is
/// incomplete from (a count, then a shard and a record number each); then the instruments marked
/// as moved (a count, then a shard and an instrument each); then the records (a count as a long,
/// then each record, in the order of its name); then T-0543's read-back state; then T-0584's
/// totals (each table a count, then each row's key and two longs, in key order); then T-0587's
/// blocks and breach states (each table a count, then each row's key and values, in key order); then
/// T-0588's pending breach releases of shard 0; then T-0523's venue commands (each shard's day, the
/// venue marks of each producer and the outstanding venue commands, [VenueCommands]); then T-0617's place in
/// RFQ's output (whether there is one, a byte, and the place as a shard's); and last a CRC-32C of every byte
/// before it.
///
/// A state has one file, byte for byte: nothing in it depends on when, by which replica or from
/// which member it was made. The format version also covers the client block's version, the
/// output record's format and the price scale: a release that changes one of them raises it.
///
/// A file whose mark, version, length or checksum is wrong is refused whole, before a record of it
/// is read. Thread safety: static methods over a file; the caller keeps writers apart.
public final class CheckpointFile {

    /// The format that this release writes and reads. T-0522 (ADR 057): 3, whose sessions are
    /// 32-bit (`(producer << 16) | local number`) and whose order ids carry the producer. T-0584
    /// (ADR 058): 4, with the totals after the read-back state, and client blocks of version 3.
    /// T-0587 (ADR 059): 5, with the blocks and breach states after the totals. T-0588 (ADR 060): 6,
    /// with shard 0's pending breach releases after them. T-0523 (ADR 061): 7, with each shard's day,
    /// the venue marks and the outstanding venue commands after them. T-0617 (ADR 067, section 10): 8, with
    /// RFQ's place after them, and RFQ's trade legs in the totals under [Totals#RFQ_PRODUCER].
    public static final int FORMAT_VERSION = 8;

    private static final long MARK = 0x4D4B_5441_4747_5243L; // "MKTAGGRC"
    private static final int PREFIX_LENGTH = Long.BYTES + Integer.BYTES + Long.BYTES;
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
        records.readBack().settle(); // T-0543: the tails in their settled form
        CRC32C checksum = new CRC32C();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            // The length is in the file's start: the body is written once to nowhere, to count it.
            CountingOutput counted = new CountingOutput();
            writeBody(records, new DataOutputStream(counted));
            long length = PREFIX_LENGTH + counted.count + Integer.BYTES;
            OutputStream raw = new BufferedOutputStream(Channels.newOutputStream(channel), BUFFER);
            DataOutputStream out = new DataOutputStream(new CheckedOutputStream(raw, checksum));
            out.writeLong(MARK);
            out.writeInt(FORMAT_VERSION);
            out.writeLong(length);
            writeBody(records, out);
            out.flush();
            new DataOutputStream(raw).writeInt((int) checksum.getValue());
            raw.flush();
            channel.force(true);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot write checkpoint " + file, e);
        }
    }

    private static void writeBody(final OrderRecords records, final DataOutputStream out) throws IOException {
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
        writeReadBack(records.readBack(), out);
        writeTotals(records.totals(), out);
        records.blockStates().write(out); // T-0587
        records.blockStates().writePendingReleases(out); // T-0588
        records.venueCommands().write(out); // T-0523
        writePlace(records.rfqPlace(), out); // T-0617
        out.flush();
    }

    private static void readBlockStates(final DataInputStream in, final BlockStates states) throws IOException {
        int blocks = in.readInt();
        for (int i = 0; i < blocks; i++) {
            int shard = in.readInt();
            KillSwitchScope scope = KillSwitchScope.fromWireValue(in.readByte());
            if (scope == null) {
                throw new IOException("a kill switch of an unknown scope");
            }
            BlockStates.BlockKey key = new BlockStates.BlockKey(shard, scope, in.readInt());
            long latest = in.readLong();
            states.restoreBlock(key, new BlockStates.Block(latest, in.readLong()));
        }
        int breaches = in.readInt();
        for (int i = 0; i < breaches; i++) {
            int shard = in.readInt();
            int firm = in.readInt();
            BreachLimit limit = BreachLimit.fromWireValue(in.readByte());
            long bits = in.readLong();
            BreachAction action = BreachAction.fromWireValue(in.readByte());
            if (limit == null || action == null) {
                throw new IOException("a breach state of an unknown limit or action");
            }
            long gap = in.readLong();
            long operatorLimit = in.readLong();
            long digest = in.readLong();
            long latest = in.readLong();
            states.restoreBreach(new BlockStates.BreachKey(shard, firm, limit),
                    new BlockStates.Breach(bits, action, gap, operatorLimit, digest, latest, in.readLong()));
        }
    }

    /// T-0588 (format 6): shard 0's pending breach releases, after the blocks and breach states.
    private static void readPendingReleases(final DataInputStream in, final BlockStates states) throws IOException {
        int pending = in.readInt();
        for (int i = 0; i < pending; i++) {
            int firm = in.readInt();
            BreachLimit limit = BreachLimit.fromWireValue(in.readByte());
            if (limit == null) {
                throw new IOException("a pending breach release of an unknown limit");
            }
            states.restorePendingRelease(new BlockStates.ReleaseKey(firm, limit), in.readLong());
        }
    }

    /// T-0584: the totals, each table in the order of its keys: a count, then each key and its two
    /// values.
    private static void writeTotals(final Totals totals, final DataOutputStream out) throws IOException {
        out.writeInt(totals.firms().size());
        for (final Map.Entry<Totals.FirmKey, Totals.Values> row : totals.firms().entrySet()) {
            out.writeInt(row.getKey().firm());
            out.writeInt(row.getKey().producer());
            writeValues(row.getValue(), out);
        }
        out.writeInt(totals.positions().size());
        for (final Map.Entry<Totals.PositionKey, Totals.Values> row : totals.positions().entrySet()) {
            out.writeInt(row.getKey().account());
            out.writeInt(row.getKey().instrument());
            out.writeInt(row.getKey().producer());
            writeValues(row.getValue(), out);
        }
        out.writeInt(totals.volumes().size());
        for (final Map.Entry<Totals.VolumeKey, Totals.Values> row : totals.volumes().entrySet()) {
            out.writeInt(row.getKey().account());
            out.writeInt(row.getKey().instrument());
            out.writeInt(row.getKey().producer());
            out.writeInt(row.getKey().shard());
            writeValues(row.getValue(), out);
        }
    }

    private static void writeValues(final Totals.Values values, final DataOutputStream out) throws IOException {
        out.writeLong(values.first());
        out.writeLong(values.second());
    }

    /// Reads the totals. T-0617: RFQ's daily volumes go to RFQ's slot of the replica as it is set, the one after
    /// its matching shards: a replica set to read more shards than the checkpoint has moves them there.
    private static void readTotals(final DataInputStream in, final Totals totals, final int rfqSlot)
            throws IOException {
        int firms = in.readInt();
        for (int i = 0; i < firms; i++) {
            Totals.FirmKey key = new Totals.FirmKey(in.readInt(), in.readInt());
            totals.restoreFirm(key, readValues(in));
        }
        int positions = in.readInt();
        for (int i = 0; i < positions; i++) {
            Totals.PositionKey key = new Totals.PositionKey(in.readInt(), in.readInt(), in.readInt());
            totals.restorePosition(key, readValues(in));
        }
        int volumes = in.readInt();
        for (int i = 0; i < volumes; i++) {
            int account = in.readInt();
            int instrument = in.readInt();
            int producer = in.readInt();
            int shard = in.readInt();
            Totals.VolumeKey key = new Totals.VolumeKey(account, instrument, producer,
                    producer == Totals.RFQ_PRODUCER ? rfqSlot : shard);
            totals.restoreVolume(key, readValues(in));
        }
    }

    private static Totals.Values readValues(final DataInputStream in) throws IOException {
        long first = in.readLong();
        return new Totals.Values(first, in.readLong());
    }

    /// T-0543: the read-back state, every map in the order of its keys.
    private static void writeReadBack(final ReadBackState state, final DataOutputStream out) throws IOException {
        out.writeLong(state.clOrdIdRetentionNanos());
        out.writeLong(state.reportHoldNanos());
        for (int shard = 0; shard < state.shardCount(); shard++) {
            out.writeLong(state.shardTime(shard));
            out.writeInt(state.lineage(shard).size());
            for (final Map.Entry<Long, Long> from : state.lineage(shard).entrySet()) {
                out.writeLong(from.getKey());
                out.writeLong(from.getValue());
            }
        }
        out.writeInt(state.producers().size());
        for (final Map.Entry<ReadBackState.ProducerKey, ReadBackState.Producer> entry
                : state.producers().entrySet()) {
            ReadBackState.Producer producer = entry.getValue();
            out.writeInt(entry.getKey().shard());
            out.writeInt(entry.getKey().producerId());
            out.writeLong(producer.highestCount());
            out.writeLong(producer.fenceIncarnation());
            out.writeLong(producer.fenceRecord());
            out.writeInt(producer.fenceEpoch());
            out.writeLong(producer.lastEntryTime());
        }
        out.writeInt(state.sessions().size());
        for (final Map.Entry<ReadBackState.SessionKey, ReadBackState.Session> entry : state.sessions().entrySet()) {
            writeSession(entry.getKey(), entry.getValue(), out);
        }
        out.writeLong(state.used().size());
        for (final Map.Entry<ReadBackState.UsedKey, ReadBackState.Used> entry : state.used().entrySet()) {
            ReadBackState.UsedKey key = entry.getKey();
            writeBytes(text(key.senderCompId()), out);
            writeBytes(text(key.clOrdId()), out);
            out.writeInt(key.shard());
            out.writeLong(key.orderId());
            out.writeInt(entry.getValue().producerId());
            out.writeByte(entry.getValue().closed() ? 1 : 0);
            out.writeLong(entry.getValue().closedAt());
        }
    }

    private static void writeSession(final ReadBackState.SessionKey key, final ReadBackState.Session session,
            final DataOutputStream out) throws IOException {
        out.writeInt(key.shard());
        writeBytes(text(key.senderCompId()), out);
        out.writeByte(session.loggedOn() ? 1 : 0);
        out.writeInt(session.number());
        out.writeInt(session.producerId());
        out.writeInt(session.producerEpoch());
        out.writeLong(session.sinceRecord());
        out.writeLong(session.sinceTime());
        List<ReadBackState.Report> tail = session.tail();
        out.writeInt(tail.size());
        for (final ReadBackState.Report report : tail) {
            ReadBackState.After after = report.after();
            out.writeLong(report.recordNumber());
            out.writeLong(report.incarnation());
            out.writeLong(report.time());
            writeBytes(report.recordBytes(), out);
            out.writeLong(after.openQuantity());
            out.writeLong(after.doneQuantity());
            out.writeLong(after.fillValue());
            writeBytes(text(after.clOrdId()), out);
            writeBytes(text(after.previousClOrdId()), out);
            writeBytes(after.blockBytes(), out);
        }
    }

    private static void writeHeading(final OrderRecords records, final DataOutputStream out) throws IOException {
        out.writeInt(records.shardCount());
        for (int shard = 0; shard < records.shardCount(); shard++) {
            writePlace(records.place(shard), out);
        }
        out.writeInt(records.incomplete().size());
        for (final Map.Entry<Integer, Long> from : records.incomplete().entrySet()) {
            out.writeInt(from.getKey());
            out.writeLong(from.getValue());
        }
    }

    /// A place: whether there is one (a byte), then its fields.
    private static void writePlace(final @Nullable Place place, final DataOutputStream out) throws IOException {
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

    /// A place as [#writePlace] writes it.
    private static @Nullable Place readPlace(final DataInputStream in) throws IOException {
        if (in.readByte() == 0) {
            return null;
        }
        long firstIncarnation = in.readLong();
        long incarnation = in.readLong();
        int recordShard = in.readInt();
        long commandNumber = in.readLong();
        int count = in.readInt();
        long recordNumber = in.readLong();
        return new Place(firstIncarnation, incarnation, recordShard, commandNumber, count, recordNumber,
                in.readLong());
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
        out.writeLong(record.fillValue());
        out.writeLong(record.replacePosition());
        writeBytes(text(record.senderCompId()), out);
        writeBytes(text(record.clOrdId()), out);
        writeBytes(text(record.previousClOrdId()), out);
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

    /// Counts the bytes written to it, and keeps none.
    private static final class CountingOutput extends OutputStream {
        private long count;

        @Override
        public void write(final int value) {
            count++;
        }

        @Override
        public void write(final byte[] source, final int offset, final int length) {
            count += length;
        }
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
            places.add(readPlace(in));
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
            return readBody(in, heading, shardCount);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read checkpoint " + file, e);
        }
    }

    /// Reads what follows the heading. The retention and the hold are at the body's end, and the
    /// state is made with them: the records are kept until then.
    private static OrderRecords readBody(final DataInputStream in, final Heading heading, final int shardCount)
            throws IOException {
        int moved = in.readInt();
        List<OrderRecords.Moved> instruments = new ArrayList<>(moved);
        for (int i = 0; i < moved; i++) {
            int shard = in.readInt();
            instruments.add(new OrderRecords.Moved(shard, in.readInt()));
        }
        long count = in.readLong();
        List<OrderRecord> kept = new ArrayList<>((int) Math.min(count, 1 << 20));
        for (long i = 0; i < count; i++) {
            kept.add(readRecord(in));
        }
        OrderRecords records = new OrderRecords(shardCount, in.readLong(), in.readLong());
        for (int shard = 0; shard < heading.places().size(); shard++) {
            Place place = heading.places().get(shard);
            if (place != null) {
                records.restorePlace(shard, place);
            }
        }
        heading.incompleteFrom().forEach(records::incompleteFrom);
        instruments.forEach(records::restoreMoved);
        kept.forEach(records::restore);
        readReadBack(in, records.readBack(), heading.places().size());
        readTotals(in, records.totals(), records.rfqSlot());
        readBlockStates(in, records.blockStates());
        readPendingReleases(in, records.blockStates());
        records.venueCommands().read(in, heading.places().size()); // T-0523
        Place rfq = readPlace(in); // T-0617
        if (rfq != null) {
            records.restoreRfqPlace(rfq);
        }
        return records;
    }

    private static void readReadBack(final DataInputStream in, final ReadBackState state, final int shards)
            throws IOException {
        for (int shard = 0; shard < shards; shard++) {
            state.restoreTime(shard, in.readLong());
            int incarnations = in.readInt();
            for (int i = 0; i < incarnations; i++) {
                long firstRecord = in.readLong();
                state.restoreLineage(shard, firstRecord, in.readLong());
            }
        }
        int producers = in.readInt();
        for (int i = 0; i < producers; i++) {
            int shard = in.readInt();
            ReadBackState.Producer producer = state.restoreProducer(new ReadBackState.ProducerKey(shard, in.readInt()));
            long highest = in.readLong();
            long incarnation = in.readLong();
            long record = in.readLong();
            int epoch = in.readInt();
            producer.restore(highest, incarnation, record, epoch, in.readLong());
        }
        int sessions = in.readInt();
        for (int i = 0; i < sessions; i++) {
            readSession(in, state);
        }
        long used = in.readLong();
        for (long i = 0; i < used; i++) {
            String sender = new String(readBytes(in), StandardCharsets.ISO_8859_1);
            String clOrdId = new String(readBytes(in), StandardCharsets.ISO_8859_1);
            int shard = in.readInt();
            long orderId = in.readLong();
            int producerId = in.readInt();
            boolean closed = in.readByte() != 0;
            state.restoreUsed(new ReadBackState.UsedKey(sender, clOrdId, shard, orderId), producerId, closed,
                    in.readLong());
        }
        state.restored();
    }

    private static void readSession(final DataInputStream in, final ReadBackState state) throws IOException {
        int shard = in.readInt();
        String sender = new String(readBytes(in), StandardCharsets.ISO_8859_1);
        ReadBackState.Session session = state.restoreSession(new ReadBackState.SessionKey(shard, sender));
        boolean loggedOn = in.readByte() != 0;
        int number = in.readInt();
        int producerId = in.readInt();
        int producerEpoch = in.readInt();
        long sinceRecord = in.readLong();
        session.restore(loggedOn, number, producerId, producerEpoch, sinceRecord, in.readLong());
        int reports = in.readInt();
        for (int i = 0; i < reports; i++) {
            long recordNumber = in.readLong();
            long incarnation = in.readLong();
            long time = in.readLong();
            byte[] record = readBytes(in);
            long open = in.readLong();
            long done = in.readLong();
            long value = in.readLong();
            String clOrdId = new String(readBytes(in), StandardCharsets.ISO_8859_1);
            String previous = new String(readBytes(in), StandardCharsets.ISO_8859_1);
            session.restore(new ReadBackState.Report(recordNumber, incarnation, time, record,
                    new ReadBackState.After(open, done, value, clOrdId, previous, readBytes(in))));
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
        long value = in.readLong();
        long replacePosition = in.readLong();
        String sender = new String(readBytes(in), StandardCharsets.ISO_8859_1);
        String clOrdId = new String(readBytes(in), StandardCharsets.ISO_8859_1);
        String previous = new String(readBytes(in), StandardCharsets.ISO_8859_1);
        OrderRecord record = new OrderRecord(new OrderRecord.Origin(shard, firstRecordNumber, incarnation,
                commandNumber, count, logPosition, orderId, instrumentId, producerId, producerEpoch), sender, clOrdId,
                readBytes(in), (flags & SUSPENDED) != 0, open);
        record.restore(done, (flags & REPLACED) != 0, value, previous, replacePosition);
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
