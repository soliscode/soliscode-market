/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.cluster.OutputRecordingScan.Place;

/// T-0584 (ADR 058, section 3) — how a gateway subscribes to a replica's totals, and what a
/// publication holds.
///
/// **A subscription request** arrives on [#STREAM_ID] at the replica's gateway endpoint (integers as
/// Agrona writes them):
///
/// | Offset | Field |
/// |-------:|-------|
/// | 0 | [#SUBSCRIBE] (int) |
/// | 4 | [ReadBackProtocol#VERSION] (int) |
/// | 8 | the gateway's producer id (int) |
/// | 12 | 1 if it asks for a whole publication, else 0 (int) |
/// | 16 | the stream to publish to (int) |
/// | 20 | the channel to publish to (a length and ASCII) |
///
/// **A publication** is one or more messages on that channel and stream:
///
/// | Offset | Field |
/// |-------:|-------|
/// | 0 | [#PUBLICATION] (int) |
/// | 4 | the version (int) |
/// | 8 | the replica's start id (long), random at each start |
/// | 16 | the subscription's sequence number (long), from 1 |
/// | 24 | [#WHOLE] or [#CHANGES] (int) |
/// | 28 | the body's whole length (int) |
/// | 32 | where this message's bytes start in the body (int) |
/// | 36 | how many bytes this message has (int), then the bytes |
///
/// **The body**, big-endian: whether the replica is incomplete (a byte), the shard count (int) and
/// each shard's place (incarnation and record
/// number, longs; 0 and 0 for none); then the firms' rows (a count, then firm, producer, exposure,
/// resting), the positions' (account, instrument, producer, bought, sold) and the daily volumes'
/// (account, instrument, producer, shard, quantity, notional), each in key order. Rows of the
/// subscriber's own producer are left out, and so are RFQ's ([Totals#RFQ_PRODUCER], T-0617, ADR 067 section 10):
/// every gateway counts RFQ's legs itself. A changes publication holds the rows changed since the
/// one before, a row that left its table with values at 0.
///
/// Thread safety: static methods and immutable values.
public final class TotalsProtocol {

    /// The stream on which a replica takes subscriptions.
    public static final int STREAM_ID = 4214;
    /// The stream on which a gateway takes publications.
    public static final int PUBLICATION_STREAM_ID = 4215;
    /// A message's type: a subscription request.
    public static final int SUBSCRIBE = 11;
    /// A message's type: a part of a publication.
    public static final int PUBLICATION = 12;
    /// A publication of every row.
    public static final int WHOLE = 1;
    /// A publication of the rows changed since the one before.
    public static final int CHANGES = 2;
    /// The most bytes of a body in one message.
    static final int CHUNK_LENGTH = 32 * 1024;
    /// The length of a publication message's header.
    static final int HEADER_LENGTH = 40;

    static final int TYPE_OFFSET = 0;
    static final int VERSION_OFFSET = 4;
    static final int PRODUCER_OFFSET = 8;
    static final int WANT_WHOLE_OFFSET = 12;
    static final int STREAM_OFFSET = 16;
    static final int CHANNEL_OFFSET = 20;
    static final int START_ID_OFFSET = 8;
    static final int SEQUENCE_OFFSET = 16;
    static final int KIND_OFFSET = 24;
    static final int TOTAL_OFFSET = 28;
    static final int CHUNK_OFFSET_OFFSET = 32;
    static final int CHUNK_LENGTH_OFFSET = 36;

    private TotalsProtocol() {
    }

    /// A firm's row, with its producer.
    ///
    /// @param key the key
    /// @param values the values
    public record FirmRow(Totals.FirmKey key, Totals.Values values) {
    }

    /// A position's row.
    ///
    /// @param key the key
    /// @param values the values
    public record PositionRow(Totals.PositionKey key, Totals.Values values) {
    }

    /// A daily volume's row.
    ///
    /// @param key the key
    /// @param values the values
    public record VolumeRow(Totals.VolumeKey key, Totals.Values values) {
    }

    /// What a publication says, for every subscriber: the places and the rows, every producer's.
    /// Taken on the applying thread between two records; written for each subscriber elsewhere.
    ///
    /// @param whole whether it holds every row
    /// @param incomplete whether the replica's state is incomplete (orders before its first records are
    ///        missing)
    /// @param incarnations each shard's place's incarnation, 0 for none
    /// @param records each shard's place's record number, 0 for none
    /// @param firms the firms' rows
    /// @param positions the positions' rows
    /// @param volumes the daily volumes' rows
    public record Snapshot(boolean whole, boolean incomplete, long[] incarnations, long[] records,
            List<FirmRow> firms,
            List<PositionRow> positions, List<VolumeRow> volumes) {

        /// Copies the lists and arrays.
        public Snapshot {
            incarnations = incarnations.clone();
            records = records.clone();
            firms = List.copyOf(firms);
            positions = List.copyOf(positions);
            volumes = List.copyOf(volumes);
        }

        /// The body for a subscriber: without its own producer's rows, and without RFQ's (T-0617).
        ///
        /// @param producerId the subscriber's producer id
        /// @return the body
        public byte[] bodyFor(final int producerId) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeBoolean(incomplete);
                out.writeInt(records.length);
                for (int shard = 0; shard < records.length; shard++) {
                    out.writeLong(incarnations[shard]);
                    out.writeLong(records[shard]);
                }
                List<FirmRow> f = firms.stream().filter(row -> published(row.key().producer(), producerId))
                        .toList();
                out.writeInt(f.size());
                for (final FirmRow row : f) {
                    out.writeInt(row.key().firm());
                    out.writeInt(row.key().producer());
                    writeValues(out, row.values());
                }
                List<PositionRow> p = positions.stream().filter(row -> published(row.key().producer(), producerId))
                        .toList();
                out.writeInt(p.size());
                for (final PositionRow row : p) {
                    out.writeInt(row.key().account());
                    out.writeInt(row.key().instrument());
                    out.writeInt(row.key().producer());
                    writeValues(out, row.values());
                }
                List<VolumeRow> v = volumes.stream().filter(row -> published(row.key().producer(), producerId))
                        .toList();
                out.writeInt(v.size());
                for (final VolumeRow row : v) {
                    out.writeInt(row.key().account());
                    out.writeInt(row.key().instrument());
                    out.writeInt(row.key().producer());
                    out.writeInt(row.key().shard());
                    writeValues(out, row.values());
                }
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
            return bytes.toByteArray();
        }
    }

    /// Whether a producer's rows go to a subscriber: not its own, and not RFQ's.
    ///
    /// @param producer the rows' producer
    /// @param subscriber the subscriber's producer id
    /// @return whether they go
    static boolean published(final int producer, final int subscriber) {
        return producer != subscriber && producer != Totals.RFQ_PRODUCER;
    }

    /// A publication's body, read.
    ///
    /// @param incomplete whether the replica's state is incomplete
    /// @param records each shard's place's record number, 0 for none
    /// @param incarnations each shard's place's incarnation
    /// @param firms the firms' rows
    /// @param positions the positions' rows
    /// @param volumes the daily volumes' rows
    public record Body(boolean incomplete, long[] records, long[] incarnations, List<FirmRow> firms,
            List<PositionRow> positions,
            List<VolumeRow> volumes) {

        /// Copies the lists and arrays.
        public Body {
            records = records.clone();
            incarnations = incarnations.clone();
            firms = List.copyOf(firms);
            positions = List.copyOf(positions);
            volumes = List.copyOf(volumes);
        }
    }

    /// The whole of a state's totals, as a snapshot.
    ///
    /// @param state the replica's state
    /// @return a whole snapshot
    static Snapshot whole(final OrderRecords state) {
        Totals totals = state.totals();
        List<FirmRow> firms = new ArrayList<>(totals.firms().size());
        totals.firms().forEach((key, values) -> firms.add(new FirmRow(key, values)));
        List<PositionRow> positions = new ArrayList<>(totals.positions().size());
        totals.positions().forEach((key, values) -> positions.add(new PositionRow(key, values)));
        List<VolumeRow> volumes = new ArrayList<>(totals.volumes().size());
        totals.volumes().forEach((key, values) -> volumes.add(new VolumeRow(key, values)));
        return new Snapshot(true, !state.incomplete().isEmpty(), incarnations(state), records(state), firms,
                positions, volumes);
    }

    /// The rows of a state's totals changed since its changes were last cleared, as a snapshot.
    ///
    /// @param state the replica's state
    /// @return a snapshot of the changes
    static Snapshot changes(final OrderRecords state) {
        Totals totals = state.totals();
        List<FirmRow> firms = new ArrayList<>(totals.changedFirms().size());
        for (final Totals.FirmKey key : totals.changedFirms()) {
            firms.add(new FirmRow(key, totals.firms().getOrDefault(key, Totals.Values.ZERO)));
        }
        List<PositionRow> positions = new ArrayList<>(totals.changedPositions().size());
        for (final Totals.PositionKey key : totals.changedPositions()) {
            positions.add(new PositionRow(key, totals.positions().getOrDefault(key, Totals.Values.ZERO)));
        }
        List<VolumeRow> volumes = new ArrayList<>(totals.changedVolumes().size());
        for (final Totals.VolumeKey key : totals.changedVolumes()) {
            volumes.add(new VolumeRow(key, totals.volumes().getOrDefault(key, Totals.Values.ZERO)));
        }
        return new Snapshot(false, !state.incomplete().isEmpty(), incarnations(state), records(state), firms,
                positions, volumes);
    }

    private static long[] incarnations(final OrderRecords state) {
        long[] values = new long[state.shardCount()];
        for (int shard = 0; shard < values.length; shard++) {
            Place place = state.place(shard);
            values[shard] = place == null ? 0L : place.incarnation();
        }
        return values;
    }

    private static long[] records(final OrderRecords state) {
        long[] values = new long[state.shardCount()];
        for (int shard = 0; shard < values.length; shard++) {
            Place place = state.place(shard);
            values[shard] = place == null ? 0L : place.recordNumber();
        }
        return values;
    }

    /// Reads a body.
    ///
    /// @param body the body's bytes
    /// @return what it holds
    /// @throws UncheckedIOException if it cannot be read
    public static Body readBody(final byte[] body) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(body))) {
            boolean incomplete = in.readBoolean();
            int shards = in.readInt();
            long[] incarnations = new long[shards];
            long[] records = new long[shards];
            for (int shard = 0; shard < shards; shard++) {
                incarnations[shard] = in.readLong();
                records[shard] = in.readLong();
            }
            int count = in.readInt();
            List<FirmRow> firms = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                Totals.FirmKey key = new Totals.FirmKey(in.readInt(), in.readInt());
                firms.add(new FirmRow(key, readValues(in)));
            }
            count = in.readInt();
            List<PositionRow> positions = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                Totals.PositionKey key = new Totals.PositionKey(in.readInt(), in.readInt(), in.readInt());
                positions.add(new PositionRow(key, readValues(in)));
            }
            count = in.readInt();
            List<VolumeRow> volumes = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                Totals.VolumeKey key = new Totals.VolumeKey(in.readInt(), in.readInt(), in.readInt(), in.readInt());
                volumes.add(new VolumeRow(key, readValues(in)));
            }
            return new Body(incomplete, records, incarnations, firms, positions, volumes);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeValues(final DataOutputStream out, final Totals.Values values) throws IOException {
        out.writeLong(values.first());
        out.writeLong(values.second());
    }

    private static Totals.Values readValues(final DataInputStream in) throws IOException {
        long first = in.readLong();
        return new Totals.Values(first, in.readLong());
    }

    /// Writes a subscription request.
    ///
    /// @param buffer where
    /// @param producerId the gateway's producer id
    /// @param wantWhole whether it asks for a whole publication
    /// @param stream the stream to publish to
    /// @param channel the channel to publish to
    /// @return the request's length
    static int subscribe(final MutableDirectBuffer buffer, final int producerId, final boolean wantWhole,
            final int stream, final String channel) {
        buffer.putInt(TYPE_OFFSET, SUBSCRIBE);
        buffer.putInt(VERSION_OFFSET, ReadBackProtocol.VERSION);
        buffer.putInt(PRODUCER_OFFSET, producerId);
        buffer.putInt(WANT_WHOLE_OFFSET, wantWhole ? 1 : 0);
        buffer.putInt(STREAM_OFFSET, stream);
        return CHANNEL_OFFSET + buffer.putStringAscii(CHANNEL_OFFSET, channel);
    }

    /// A subscription request, read.
    ///
    /// @param producerId the gateway's producer id
    /// @param wantWhole whether it asks for a whole publication
    /// @param stream the stream to publish to
    /// @param channel the channel to publish to
    record Request(int producerId, boolean wantWhole, int stream, String channel) {
    }

    /// Reads a subscription request.
    ///
    /// @return the request, or `null` if it is not one of this version
    static @Nullable Request readRequest(final DirectBuffer buffer, final int offset, final int length) {
        if (length < CHANNEL_OFFSET + Integer.BYTES || buffer.getInt(offset + TYPE_OFFSET) != SUBSCRIBE
                || buffer.getInt(offset + VERSION_OFFSET) != ReadBackProtocol.VERSION) {
            return null;
        }
        int channelLength = buffer.getInt(offset + CHANNEL_OFFSET);
        if (channelLength < 0 || CHANNEL_OFFSET + Integer.BYTES + channelLength > length) {
            return null;
        }
        byte[] channel = new byte[channelLength];
        buffer.getBytes(offset + CHANNEL_OFFSET + Integer.BYTES, channel);
        return new Request(buffer.getInt(offset + PRODUCER_OFFSET), buffer.getInt(offset + WANT_WHOLE_OFFSET) != 0,
                buffer.getInt(offset + STREAM_OFFSET), new String(channel, StandardCharsets.US_ASCII));
    }

    /// Cuts a body into publication messages.
    ///
    /// @param startId the replica's start id
    /// @param sequence the subscription's sequence number
    /// @param kind [#WHOLE] or [#CHANGES]
    /// @param body the body
    /// @return the messages, in order
    static List<byte[]> messages(final long startId, final long sequence, final int kind, final byte[] body) {
        List<byte[]> messages = new ArrayList<>(Math.max(1, (body.length + CHUNK_LENGTH - 1) / CHUNK_LENGTH));
        int at = 0;
        do {
            int length = Math.min(CHUNK_LENGTH, body.length - at);
            byte[] message = new byte[HEADER_LENGTH + length];
            UnsafeBuffer view = new UnsafeBuffer(message);
            view.putInt(TYPE_OFFSET, PUBLICATION);
            view.putInt(VERSION_OFFSET, ReadBackProtocol.VERSION);
            view.putLong(START_ID_OFFSET, startId);
            view.putLong(SEQUENCE_OFFSET, sequence);
            view.putInt(KIND_OFFSET, kind);
            view.putInt(TOTAL_OFFSET, body.length);
            view.putInt(CHUNK_OFFSET_OFFSET, at);
            view.putInt(CHUNK_LENGTH_OFFSET, length);
            view.putBytes(HEADER_LENGTH, body, at, length);
            messages.add(message);
            at += length;
        } while (at < body.length);
        return messages;
    }
}
