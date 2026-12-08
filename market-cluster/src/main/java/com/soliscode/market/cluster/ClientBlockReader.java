/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.cluster.ClientBlockException.Reason;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.transport.codec.sbe.generated.MatchingCommandDecoder;

import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.codecs.MessageHeaderDecoder;
import io.aeron.cluster.codecs.SessionMessageHeaderDecoder;
import io.aeron.logbuffer.Header;

/// T-0520, ADR 054 (ADR 041, "Reading the block"): reads the entries of a shard's log that output
/// records point at, from the log's recording in a member's archive, and decodes their client
/// blocks.
///
/// An output record names the log position at which its entry ends, and there is no index from a
/// position to an entry. So the reader replays the log forward, from a position that is known to be
/// the end of an earlier entry, to the last position asked for, and takes the entries that end at
/// the positions asked for. Each replay has a start and a length: nothing past the last position is
/// read, and the reader never starts again from a position that it only walked past.
///
/// It is given only the places of records that the reader by identity has delivered
/// ([OutputRecordingReader#openWithBlocks]): that reader has found each record in the recording as
/// it is now, so a position is never one whose entry a restore has replaced. It is not a class for
/// a consumer to call with a place that it saved.
///
/// Thread safety: one thread. It allocates: it is not on the order path.
public final class ClientBlockReader {

    /// Where a matching command's type is in its SBE body.
    private static final int COMMAND_TYPE_OFFSET = MatchingCommandDecoder.commandTypeEncodingOffset();

    private final MemberArchive archive;
    private final long logRecordingId;

    /// What the log holds at a record's position.
    ///
    /// @param kind the entry's kind ([ClusterProtocol#COMMAND], [ClusterProtocol#SUSPENDED], ...)
    /// @param producerId the producer that sent the entry: a session id in a block is that
    ///        gateway's own
    /// @param producerEpoch the producer's epoch
    /// @param timestamp the entry's time in the log, as the matching service saw it
    /// @param commandType for a [ClusterProtocol#COMMAND], the matching command's type
    ///        (`CommandType`'s wire value); 0 for any other kind
    /// @param block the entry's client block, or `null` for an entry that has none by design: a
    ///        cancel, an admin command, a move's entry
    /// @param clientSequence the number of the client's message that the entry came from, or 0
    ///        (T-0543)
    /// @param session for a [ClusterProtocol#SESSION_LOGON] or [ClusterProtocol#SESSION_LOGOFF], the
    ///        session; `null` for any other kind
    /// @param end for a [ClusterProtocol#SUSPENDED_END], the order and the reason; `null` for any
    ///        other kind
    public record Entry(int kind, int producerId, int producerEpoch, long timestamp, int commandType,
            ClientBlock.@Nullable Order block, long clientSequence, @Nullable Session session,
            @Nullable SuspendedEnd end) {

        /// An entry with no client sequence number, session or end.
        ///
        /// @param kindArg the entry's kind
        /// @param producerIdArg the producer that sent it
        /// @param producerEpochArg the producer's epoch
        /// @param timestampArg the entry's time in the log
        /// @param commandTypeArg a command's type, or 0
        /// @param blockArg the entry's client block, or `null`
        public Entry(final int kindArg, final int producerIdArg, final int producerEpochArg,
                final long timestampArg, final int commandTypeArg, final ClientBlock.@Nullable Order blockArg) {
            this(kindArg, producerIdArg, producerEpochArg, timestampArg, commandTypeArg, blockArg, 0L, null, null);
        }
    }

    /// T-0543: the session that a logon or logoff entry names.
    ///
    /// @param number the session's number in its producer's commands
    /// @param senderCompId the session's `SenderCompID`
    public record Session(int number, String senderCompId) {
    }

    /// T-0543: what a suspended order's end entry says.
    ///
    /// @param orderId the order
    /// @param reason [ClusterProtocol#END_EXPIRED] or [ClusterProtocol#END_CANCELLED]
    /// @param clOrdId the `ClOrdID` of the client's cancel, empty for an expiry
    public record SuspendedEnd(long orderId, int reason, String clOrdId) {
    }

    /// Creates the reader.
    ///
    /// @param archiveArg replays the member's archive
    /// @param logRecordingIdArg the recording of the shard's log in that archive
    ClientBlockReader(final MemberArchive archiveArg, final long logRecordingIdArg) {
        this.archive = archiveArg;
        this.logRecordingId = logRecordingIdArg;
    }

    /// Closes the subscription that the reader keeps for its replays.
    void close() {
        archive.close();
    }

    /// Reads the entries of some records.
    ///
    /// @param from a log position at or before the start of the first record's entry: the end of an
    ///        earlier entry, or 0. The replay starts at the later of it and the start of the kept log
    /// @param places the records' places, in the output's order (their positions never go down);
    ///        several records of one entry share a position
    /// @param entries receives, for each place and in the same order, its entry
    /// @throws ClientBlockException if an entry is refused; the message names it
    void read(final long from, final List<Place> places, final List<Entry> entries) {
        if (places.isEmpty()) {
            return;
        }
        MemberArchive.Recording log = archive.describe(logRecordingId);
        Place first = places.get(0);
        if (first.logPosition() <= log.startPosition()) {
            throw refused(Reason.BEFORE_KEPT_LOG, first, "the member's log starts at position "
                    + log.startPosition() + ": the entry is no longer kept");
        }
        Walk walk = new Walk(places, entries);
        long start = Math.max(from, log.startPosition());
        archive.replay(logRecordingId, start, places.get(places.size() - 1).logPosition(), walk);
        walk.finish();
    }

    private static ClientBlockException refused(final Reason reason, final Place place, final String found) {
        return new ClientBlockException(reason, "shard " + place.shard() + ", log position " + place.logPosition()
                + " (record " + place.recordNumber() + ": incarnation " + Long.toHexString(place.incarnation())
                + ", command " + place.commandNumber() + ", count " + place.count() + "): " + found);
    }

    /// One replay: matches the log's entries, by where they end, with the places asked for.
    static final class Walk implements MemberArchive.Fragments {
        private final List<Place> places;
        private final List<Entry> entries;
        private final MessageHeaderDecoder messageHeader = new MessageHeaderDecoder();
        private final SessionMessageHeaderDecoder sessionHeader = new SessionMessageHeaderDecoder();
        private int next;

        Walk(final List<Place> placesArg, final List<Entry> entriesArg) {
            this.places = placesArg;
            this.entries = entriesArg;
        }

        @Override
        public boolean onMessage(final DirectBuffer buffer, final int offset, final int length, final Header header) {
            long end = header.position();
            Place wanted = places.get(next);
            if (end < wanted.logPosition()) {
                return true; // an entry between two that were asked for
            }
            if (end > wanted.logPosition()) {
                throw notAnEntry(wanted);
            }
            messageHeader.wrap(buffer, offset);
            if (messageHeader.schemaId() != MessageHeaderDecoder.SCHEMA_ID
                    || messageHeader.templateId() != SessionMessageHeaderDecoder.TEMPLATE_ID) {
                throw notAnEntry(wanted); // a timer, a term change: nothing that writes a record
            }
            sessionHeader.wrap(buffer, offset + MessageHeaderDecoder.ENCODED_LENGTH, messageHeader.blockLength(),
                    messageHeader.version());
            Entry entry = entry(wanted, sessionHeader.timestamp(), buffer, offset + AeronCluster.SESSION_HEADER_LENGTH,
                    length - AeronCluster.SESSION_HEADER_LENGTH);
            while (next < places.size() && places.get(next).logPosition() == end) {
                entries.add(entry);
                next++;
            }
            return next < places.size();
        }

        void finish() {
            if (next < places.size()) {
                throw notAnEntry(places.get(next));
            }
        }

        private static ClientBlockException notAnEntry(final Place place) {
            return refused(Reason.NOT_AN_ENTRY, place, "no request of a client ends at that position of the log");
        }

        private static Entry entry(final Place place, final long timestamp, final DirectBuffer buffer,
                final int offset, final int length) {
            if (length < ClusterProtocol.HEADER_LENGTH) {
                throw refused(Reason.BAD_LENGTH, place, "an entry of " + length + " bytes, shorter than a header");
            }
            int kindField = buffer.getInt(offset + ClusterProtocol.KIND_OFFSET);
            if (ClusterProtocol.versionOf(kindField) != ClusterProtocol.FORMAT_VERSION) {
                throw refused(Reason.OTHER_FORMAT, place, "an entry of format version "
                        + ClusterProtocol.versionOf(kindField) + "; this release reads version "
                        + ClusterProtocol.FORMAT_VERSION);
            }
            int kind = ClusterProtocol.kindOf(kindField);
            int blockOffset = ClusterProtocol.HEADER_LENGTH + (kind == ClusterProtocol.COMMAND
                    ? MatchingProtocol.COMMAND_LENGTH : 0);
            boolean hasBlock = kind == ClusterProtocol.SUSPENDED
                    || (kind == ClusterProtocol.COMMAND && length > blockOffset);
            int commandType = kind == ClusterProtocol.COMMAND && length >= blockOffset
                    ? buffer.getByte(offset + ClusterProtocol.HEADER_LENGTH + COMMAND_TYPE_OFFSET) & 0xFF : 0;
            if (commandType == CommandType.NEW_ORDER.wireValue() && !hasBlock) {
                // T-0539: never read as "no block by design", which is a cancel's answer.
                throw refused(Reason.NO_BLOCK, place, "a new order's entry with no client block");
            }
            int body = offset + ClusterProtocol.HEADER_LENGTH;
            int bodyLength = length - ClusterProtocol.HEADER_LENGTH;
            return new Entry(kind, buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET),
                    buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET), timestamp, commandType,
                    hasBlock ? block(place, buffer, offset + blockOffset, length - blockOffset) : null,
                    buffer.getLong(offset + ClusterProtocol.CLIENT_SEQUENCE_OFFSET),
                    session(place, kind, buffer, body, bodyLength), end(place, kind, buffer, body, bodyLength));
        }

        private static @Nullable SuspendedEnd end(final Place place, final int kind, final DirectBuffer buffer,
                final int body, final int bodyLength) {
            if (kind != ClusterProtocol.SUSPENDED_END) {
                return null;
            }
            int fixed = MatchingProtocol.shortestBody(kind);
            int stated = bodyLength < fixed ? -1 : buffer.getShort(body + fixed - Short.BYTES) & 0xFFFF;
            if (stated < 0 || stated > ClusterProtocol.MAX_CLORDID_LENGTH || bodyLength != fixed + stated) {
                throw refused(Reason.BAD_LENGTH, place, "a suspended order's end with a body of " + bodyLength
                        + " bytes");
            }
            byte[] clOrdId = new byte[stated];
            buffer.getBytes(body + fixed, clOrdId);
            return new SuspendedEnd(buffer.getLong(body), buffer.getInt(body + Long.BYTES),
                    new String(clOrdId, StandardCharsets.ISO_8859_1));
        }

        private static @Nullable Session session(final Place place, final int kind, final DirectBuffer buffer,
                final int body, final int bodyLength) {
            if (kind != ClusterProtocol.SESSION_LOGON && kind != ClusterProtocol.SESSION_LOGOFF) {
                return null;
            }
            int stated = bodyLength < Integer.BYTES + Short.BYTES ? -1 : buffer.getShort(body + Integer.BYTES) & 0xFFFF;
            if (stated < 0 || bodyLength != Integer.BYTES + Short.BYTES + stated) {
                throw refused(Reason.BAD_LENGTH, place, "a session entry whose SenderCompID says " + stated
                        + " bytes in a body of " + bodyLength);
            }
            byte[] sender = new byte[stated];
            buffer.getBytes(body + Integer.BYTES + Short.BYTES, sender);
            return new Session(buffer.getInt(body), new String(sender, StandardCharsets.ISO_8859_1));
        }

        private static ClientBlock.Order block(final Place place, final DirectBuffer buffer, final int offset,
                final int length) {
            byte[] bytes = new byte[Math.max(length, 0)];
            buffer.getBytes(offset, bytes);
            try {
                return ClientBlock.decode(bytes, 0, bytes.length);
            } catch (final ClientBlock.RefusedException e) {
                Reason reason = switch (e.refusal()) {
                    case UNKNOWN_VERSION -> Reason.UNKNOWN_VERSION;
                    case UNKNOWN_TYPE -> Reason.UNKNOWN_TYPE;
                    case BAD_LENGTH -> Reason.BAD_LENGTH;
                    case BAD_VALUE -> Reason.BAD_VALUE;
                };
                ClientBlockException refused = refused(reason, place, String.valueOf(e.getMessage()));
                refused.initCause(e);
                throw refused;
            }
        }
    }
}
