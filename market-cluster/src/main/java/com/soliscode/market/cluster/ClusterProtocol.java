/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.DirectBuffer;

import com.soliscode.market.api.Transport;

/// ADR 041 — the layout of the messages between the matching cluster and its clients.
///
/// All integers are little-endian, as Agrona writes them.
///
/// **Ingress** (client → cluster log), every message:
///
/// | Offset | Field | |
/// |-------:|-------|-|
/// | 0 | kind | int: the format version in its high byte, then the kind ([#COMMAND], [#REPLAY], ...) |
/// | 4 | producerId | int: the session or admin process that sent it |
/// | 8 | producerEpoch | int: the epoch that the shard gave the producer ([#OPEN_EPOCH], T-0543) |
/// | 12 | requestNumber | long: per producer and epoch, from 1, no gaps |
/// | 20 | clientSequence | long: the number of the client's message that the request came from, or 0 (T-0543) |
/// | 28 | body | per kind |
///
/// Bodies: [#COMMAND] — an SBE `MatchingCommand` ([MatchingProtocol#COMMAND_LENGTH] bytes) and, for a new order, its
/// client block behind it (T-0520, below); [#SUSPENDED] — a client block alone;
/// [#COLLAR] — price protection ordinal (int), width
/// in basis points (int), collar reference ordinal (int); [#REPLAY] — the first and last event
/// numbers wanted (long, long). A replay request is not deduplicated and changes no state.
/// [#BOOK_REFRESH] (T-0266) — a token (long): every member writes a market-data record of every book
/// and trading state of its shard, then a [#OUT_REFRESHED] record with the token. It is not
/// deduplicated either; being in the log, every member writes the same records at the same point.
/// [#ADD_OUTPUT_DESTINATION] (T-0266) — an endpoint's length (int), then the endpoint (ASCII,
/// `aeron:udp?endpoint=host:port`): every member adds it to its output publication, which then
/// reaches a consumer the members were not started with (a market-data process added by a
/// scale-up). Adding one already there changes nothing; the added ones are in the snapshot.
///
/// **The format version** (T-0511): every ingress message, acknowledgement and output record has it
/// in the high byte of its kind ([#versioned], [#versionOf], [#kindOf]). A request of another
/// version is acknowledged [#WRONG_VERSION] and changes nothing: a log written by a release before
/// T-0511 has version 0.
///
/// **The client block** (T-0520, ADR 054; ADR 041, "The client block in the log entry"): the order
/// as the gateway accepted it, in `market-api`'s `ClientBlock` layout, at most
/// [MatchingProtocol#MAX_BLOCK_LENGTH] bytes. A new order's [#COMMAND] carries it behind the command; the service
/// copies and decodes the command alone. An order that entered suspended has no command: its entry
/// is a [#SUSPENDED], a numbered request that the service passes by, writing one
/// [#OUT_SUSPENDED] record with no body. Readers of the log's recording decode the block
/// ([ClientBlockReader]). Kind 13 and record kind 7 are kept for the cancel of a suspended order
/// (T-0496).
///
/// **Lengths** (T-0520): a message shorter than its header is dropped. Each kind has a shortest
/// body ([#wholeEntry]); a numbered request that is shorter, or longer than
/// [#MAX_MESSAGE_LENGTH], is acknowledged [#REFUSED] and changes nothing but its producer's mark
/// and the command number, and one that is not numbered is dropped. Values are not checked.
///
/// **The log incarnation** (T-0511, ADR 054): a random 64-bit number, never 0, that a client
/// proposes ([#INCARNATION]: the proposed number, a long). The first proposal applied sets the
/// shard's incarnation and takes a command number; a later one changes nothing. Each is answered
/// with an [#INCARNATION_REPLY]: the shard's incarnation, and the log position at which the last
/// client message that wrote an output record ended (the restore boundary, for a fork). A numbered
/// request applied while the shard has none is refused ([#NO_INCARNATION]). A [#FORK] (the new
/// number, then the restore boundary, both longs) is a numbered request that starts a new
/// incarnation in the same log.
///
/// **Egress** (leader → the client that sent the message): [#ACK_LENGTH] bytes — kind
/// [#ACK], producerId, producerEpoch, requestNumber, outcome ([#APPLIED], [#DUPLICATE],
/// [#STALE_EPOCH], [#GAP], [#NO_INCARNATION], [#WRONG_VERSION], [#EXHAUSTED], [#REFUSED]), the command number it
/// was applied as (0 if not applied), and the number
/// of the last record of the output stream when it was answered: a consumer that has not seen that
/// record asks for it ([OutputStreamReader]), so a record lost at the stream's tail is not waited for
/// until the next one.
///
/// A producer's requests are applied strictly in their numbers' order, each one past the last: a
/// request that skips ahead is refused ([#GAP]), so that a request lost in a leader change cannot be
/// overtaken by a later one and then discarded as a duplicate.
///
/// **Output stream** (leader → every consumer), per record: eventNumber (long), commandNumber
/// (long), record kind (int, with the format version: [#OUT_EVENT], [#OUT_MIGRATION], [#OUT_MD],
/// [#OUT_REFRESHED], [#OUT_INCARNATION]), the shard (int), the log incarnation (long), the record's
/// count within its command, from 1 (int), and the log position at which its entry ends (long);
/// then the body: an SBE `MatchingEvent`, a migration record, a market-data record, a refresh token
/// (long), or a change of incarnation. Record numbers start at 1 and have no gaps. A record is at
/// most [#MAX_RECORD_LENGTH] bytes.
///
/// **A record's identity** (T-0511, ADR 054) is `(incarnation, shard, command number, count)`. Every
/// entry that writes records has a command number of its own, so the count starts at 1 with each.
/// An [#OUT_INCARNATION] record is the first of a new log and the record of a fork; its body is the
/// parent incarnation (long, 0 for a new log), the first command number of the new one (long), the
/// log position of the fork entry (long, 0 for a new log) and the restore boundary (long).
///
/// **Market data** (T-0266): an [#OUT_MD] record's body is its market-data number (long: the shard's
/// own count of market-data records, from 1, with no gaps, the same on every member), then one
/// matching event as market data sees it (a book snapshot or delta, a trade, a trading state, a
/// system event), in the encoding of `market-api`'s `MatchingEventCodec` (`market-marketdata`'s
/// until T-0524). A consumer that does not read market data skips these records.
///
/// **Migration** (ADR 041, "Migration"; T-0092): the session's migration agent moves an instrument
/// between shards with these requests, numbered and deduplicated as commands are:
///
/// | Kind | To | Body |
/// |------|----|------|
/// | [#MIGRATE_BEGIN] | source | instrument |
/// | [#MIGRATE_LOAD] | target | instrument, the copy's source command number, total length, offset, bytes |
/// | [#MIGRATE_APPLY] | target | instrument, source command number, source log timestamp, SBE `MatchingCommand` |
/// | [#MIGRATE_FENCE] | source | instrument |
/// | [#MIGRATE_ACTIVATE] | target | instrument, last source command number |
/// | [#MIGRATE_CANCEL] | either | instrument |
///
/// Instruments, lengths and offsets are ints; command numbers and timestamps longs.
///
/// The shards answer on their output streams with [#OUT_MIGRATION] records: subtype (int),
/// instrument (int), then per subtype — [#MIG_COPY]: source command number (long), total length
/// (int), offset (int), bytes; [#MIG_TAP]: source command number (long), log timestamp (long), SBE
/// `MatchingCommand`; [#MIG_FENCED]: last tapped source command number (long); [#MIG_LOADED],
/// [#MIG_ACTIVATED], [#MIG_REFUSED]: target command number (long).
public final class ClusterProtocol {

    /// Ingress kind: a command of the shard's service (T-0616: its body is the service's; a matching
    /// shard's is laid out in [MatchingProtocol]).
    public static final int COMMAND = 1;
    /// Ingress kind: a market-order collar change (ADR 041 item 2: configuration through the log).
    public static final int COLLAR = 2;
    /// Ingress kind: a consumer asks the leader to publish the output stream again from an event.
    public static final int REPLAY = 3;
    /// Ingress kind: a market-data consumer asks for every book and trading state of the shard (T-0266).
    public static final int BOOK_REFRESH = 5;
    /// Ingress kind: a state digest request (T-0616: moved from the matching service). Every member
    /// computes a CRC of its state, so that a test, or an operator, can check the members agree.
    /// Changes no state, takes no command number.
    public static final int DIGEST = 4;
    /// Ingress kind: a consumer asks to be added to the output stream's destinations (T-0266).
    public static final int ADD_OUTPUT_DESTINATION = 6;
    // Kind 7 was FENCE (T-0269) until T-0543: [#OPEN_EPOCH] is the fence now. It is not used again.

    /// Ingress kind: a client proposes the log's incarnation (T-0511). Not numbered.
    public static final int INCARNATION = 8;
    /// Ingress kind: a numbered request that starts a new incarnation in a restored log (T-0511).
    public static final int FORK = 9;

    /// Ingress kind: an order that entered suspended (T-0520): a numbered request whose body is its
    /// client block. The service applies nothing and writes one [#OUT_SUSPENDED] record.
    public static final int SUSPENDED = 12;
    /// Ingress kind: the end of a suspended order (T-0543, ADR 056 section 2): a numbered request
    /// whose body is the order's id (long), the reason ([#END_EXPIRED] or [#END_CANCELLED], int) and
    /// the `ClOrdID` of the client's cancel (a 16-bit length and that many bytes; none for an expiry).
    /// The service applies nothing and writes one [#OUT_SUSPENDED_END] record.
    public static final int SUSPENDED_END = 13;
    /// Ingress kind: a producer asks for its epoch (T-0543, ADR 056 section 1). Not numbered: it is
    /// what a producer sends before its first numbered request. Its body is a token (long) that the
    /// answer repeats. The service gives the producer an epoch that its log has never given, sets
    /// the producer's request mark to 0, writes one [#OUT_FENCE] record and answers with an
    /// [#EPOCH_GRANT]. From this entry on, a request of an earlier epoch of the producer is refused.
    public static final int OPEN_EPOCH = 14;
    /// Ingress kind: a session logged on at the producer (T-0543): a numbered request whose body is
    /// the session's number in the producer's commands (int) and its `SenderCompID` (a 16-bit
    /// length and that many ISO-8859-1 bytes). The service applies nothing and writes one
    /// [#OUT_SESSION] record.
    public static final int SESSION_LOGON = 15;
    /// Ingress kind: a session logged off (T-0543); the body is a [#SESSION_LOGON]'s.
    public static final int SESSION_LOGOFF = 16;
    /// Ingress kind: a producer that has sent this shard nothing for a while says that it is there
    /// (T-0543): a numbered request with no body. The service writes one [#OUT_ALIVE] record.
    public static final int ALIVE = 17;

    /// Ingress kind: the source starts copying and tapping an instrument.
    public static final int MIGRATE_BEGIN = 20;
    /// Ingress kind: a chunk of an instrument's copy, for the target.
    public static final int MIGRATE_LOAD = 21;
    /// Ingress kind: one of the source's commands for a moving instrument, for the target.
    public static final int MIGRATE_APPLY = 22;
    /// Ingress kind: the source stops taking the instrument.
    public static final int MIGRATE_FENCE = 23;
    /// Ingress kind: the target takes the instrument, once it has applied the source's last command.
    public static final int MIGRATE_ACTIVATE = 24;
    /// Ingress kind: a move abandoned before its fence.
    public static final int MIGRATE_CANCEL = 25;

    /// Egress kind: the outcome of a request.
    public static final int ACK = 10;
    /// Egress kind: the answer to an [#INCARNATION] proposal (T-0511).
    public static final int INCARNATION_REPLY = 11;
    /// Egress kind: the answer to an [#OPEN_EPOCH] (T-0543): the header's epoch is the one given and
    /// its request field the asker's token, then the fence record's number and its incarnation.
    /// T-0588 (ADR 060, section 2): an epoch of 0 is a refusal: the open's lease token is lower
    /// than one the shard has granted the producer under; the asker is fenced.
    public static final int EPOCH_GRANT = 26;
    /// Egress kind: the leader's ring no longer holds the first record of a [#REPLAY] request
    /// (T-0543): the first record asked for, and the oldest that the ring holds. Nothing is
    /// published again for that request.
    public static final int REPLAY_REFUSED = 27;

    /// The version of the formats of this class. 0 is every release before T-0511, 1 is T-0511's
    /// and T-0533's, 2 is T-0520's (the client block, the entry limit, the suspended order), and 3
    /// is T-0543's (the epoch that the shard gives, the client's sequence number in the header, the
    /// session, alive and suspended-end entries), 4 is T-0522's (a command's 32-bit session, a
    /// longer output event with the session; ADR 057), and 5 is T-0588's (the lease token in an
    /// [#OPEN_EPOCH]; ADR 060), and 6 is T-0606's (a fill's order's ClOrdID, ExecInst flags, firm and time:
    /// a longer output event; ADR 064).
    public static final int FORMAT_VERSION = 6;

    /// Outcome: applied, with a new command number.
    public static final int APPLIED = 0;
    /// Outcome: already applied before (a resend); nothing done.
    public static final int DUPLICATE = 1;
    /// Outcome: refused, because the request's epoch is not the one that the shard last gave the
    /// producer: another process of the producer has opened a newer one (this one is fenced), or
    /// the request was sent in an epoch that this log never gave.
    public static final int STALE_EPOCH = 2;
    /// Outcome: refused, because an earlier request of the producer is missing (it was lost in a
    /// leader change); the producer resends from its oldest unacknowledged request.
    public static final int GAP = 3;

    /// Outcome: refused, because the shard has no incarnation yet (T-0511); the producer proposes
    /// one and resends from its oldest unacknowledged request, as after a gap.
    public static final int NO_INCARNATION = 4;
    /// Outcome: refused, because the request is of another format version (T-0511); nothing done,
    /// and the shard closes the sender's session.
    public static final int WRONG_VERSION = 5;
    /// Outcome: done, and nothing changed, because the shard's command numbers are past what a fill
    /// id holds ([MatchingProtocol#FILL_ID_COMMAND_LIMIT], T-0511).
    public static final int EXHAUSTED = 6;

    /// Outcome: done, and nothing changed: a [#FORK] whose incarnation is 0 or could be taken for one
    /// the log has had (T-0511), or a request whose length is not one its kind can have (T-0520).
    public static final int REFUSED = 7;

    /// Offset of the kind.
    public static final int KIND_OFFSET = 0;
    /// Offset of the producer id.
    public static final int PRODUCER_OFFSET = 4;
    /// Offset of the producer epoch.
    public static final int EPOCH_OFFSET = 8;
    /// Offset of the request number.
    public static final int REQUEST_OFFSET = 12;
    /// Offset of the client's sequence number (T-0543): the number of the client's message that a
    /// numbered request came from, or 0 for a request that the producer made itself. No member
    /// reads it.
    public static final int CLIENT_SEQUENCE_OFFSET = 20;
    /// Length of the ingress header; the body starts here.
    public static final int HEADER_LENGTH = 28;

    /// The second of the venue's time that an epoch counts from: 2026-01-01T00:00:00Z. An epoch
    /// that a shard gives is at least its log's time in seconds since then.
    public static final long EPOCH_ORIGIN_SECONDS = 1_767_225_600L;
    /// A [#SUSPENDED_END]'s reason: the order's expiry.
    public static final int END_EXPIRED = Transport.END_EXPIRED;
    /// A [#SUSPENDED_END]'s reason: its client's cancel.
    public static final int END_CANCELLED = Transport.END_CANCELLED;

    /// Offset of an ack's outcome.
    public static final int ACK_OUTCOME_OFFSET = 20;
    /// Offset of an ack's command number.
    public static final int ACK_COMMAND_OFFSET = 24;
    /// Offset of an ack's last output record number.
    public static final int ACK_EVENT_OFFSET = 32;
    /// Length of an ack.
    public static final int ACK_LENGTH = 40;

    /// Offset of an output record's event number.
    public static final int OUT_EVENT_OFFSET = 0;
    /// Offset of an output record's command number.
    public static final int OUT_COMMAND_OFFSET = 8;
    /// Offset of an output record's kind.
    public static final int OUT_KIND_OFFSET = 16;
    /// Offset of an output record's shard (T-0511).
    public static final int OUT_SHARD_OFFSET = 20;
    /// Offset of an output record's log incarnation (T-0511).
    public static final int OUT_INCARNATION_OFFSET = 24;
    /// Offset of an output record's count within its command, from 1 (T-0511).
    public static final int OUT_COUNT_OFFSET = 32;
    /// Offset of the log position at which an output record's entry ends (T-0511).
    public static final int OUT_POSITION_OFFSET = 36;
    /// Offset of an output record's body.
    public static final int OUT_BODY_OFFSET = 44;
    /// Output record kind: a matching event.
    public static final int OUT_EVENT = 1;
    /// Output record kind: a migration record.
    public static final int OUT_MIGRATION = 2;
    /// Output record kind: a market-data record (T-0266).
    public static final int OUT_MD = 3;
    /// Output record kind: the end of a book refresh (T-0266), with the requester's token.
    public static final int OUT_REFRESHED = 4;
    /// Output record kind: a change of incarnation (T-0511).
    public static final int OUT_INCARNATION = 5;
    /// Output record kind: an order that entered suspended (T-0520). It has no body: the order is
    /// the client block of the entry at the record's log position.
    public static final int OUT_SUSPENDED = 6;
    /// Output record kind: the end of a suspended order (T-0543). It has no body: the order and the
    /// reason are in the entry at the record's log position.
    public static final int OUT_SUSPENDED_END = 7;
    /// Output record kind: the fence record (T-0543, ADR 056 section 1): a producer was given an
    /// epoch. Its body is the producer's id and the epoch (ints). Every request of the producer
    /// that was applied in an earlier epoch has its records before this one.
    public static final int OUT_FENCE = 8;
    /// Output record kind: a session logged on or off (T-0543). It has no body: the entry at the
    /// record's log position says which, and names the session.
    public static final int OUT_SESSION = 9;
    /// Output record kind: a producer said that it is there (T-0543). It has no body.
    public static final int OUT_ALIVE = 10;
    /// Length of an [#OUT_FENCE] record's body.
    public static final int OUT_FENCE_BODY_LENGTH = 8;
    /// Offset, in an [#EPOCH_GRANT], of the fence record's number.
    public static final int GRANT_RECORD_OFFSET = 20;
    /// Offset, in an [#EPOCH_GRANT], of the fence record's incarnation.
    public static final int GRANT_INCARNATION_OFFSET = 28;
    /// Length of an [#EPOCH_GRANT].
    public static final int GRANT_LENGTH = 36;
    /// Offset, in a [#REPLAY_REFUSED], of the first record that was asked for.
    public static final int REFUSED_FROM_OFFSET = 20;
    /// Offset, in a [#REPLAY_REFUSED], of the oldest record that the ring holds.
    public static final int REFUSED_OLDEST_OFFSET = 28;
    /// Length of a [#REPLAY_REFUSED].
    public static final int REFUSED_LENGTH = 36;
    /// The longest `SenderCompID` in a [#SESSION_LOGON].
    public static final int MAX_SENDER_LENGTH = 64;
    /// The longest `ClOrdID` in a [#SUSPENDED_END]: a matching command's.
    public static final int MAX_CLORDID_LENGTH = 64;
    /// Length of an [#OUT_INCARNATION] record's body.
    public static final int OUT_INCARNATION_BODY_LENGTH = 32;
    /// Offset, in an [#INCARNATION_REPLY], of the shard's incarnation.
    public static final int REPLY_INCARNATION_OFFSET = 20;
    /// Offset, in an [#INCARNATION_REPLY], of the restore boundary.
    public static final int REPLY_BOUNDARY_OFFSET = 28;
    /// Length of an [#INCARNATION_REPLY].
    public static final int REPLY_LENGTH = 36;
    /// Offset, in an [#OUT_MD] record, of its market-data number.
    public static final int OUT_MD_NUMBER_OFFSET = OUT_BODY_OFFSET;
    /// Offset, in an [#OUT_MD] record, of the encoded event.
    public static final int OUT_MD_BODY_OFFSET = OUT_BODY_OFFSET + 8;

    /// Migration record: a chunk of the source's copy of the instrument.
    public static final int MIG_COPY = 1;
    /// Migration record: a source command for the instrument.
    public static final int MIG_TAP = 2;
    /// Migration record: the source has stopped taking the instrument.
    public static final int MIG_FENCED = 3;
    /// Migration record: the target has restored the copy (the instrument is its shadow).
    public static final int MIG_LOADED = 4;
    /// Migration record: the target trades the instrument.
    public static final int MIG_ACTIVATED = 5;
    /// Migration record: the target refused a migration request (see the member's log).
    public static final int MIG_REFUSED = 6;
    /// The largest chunk of a copy, in a request or a record.
    public static final int MIG_CHUNK = 400;

    /// The output stream's default stream id.
    public static final int OUTPUT_STREAM_ID = 4100;

    /// The longest ingress or egress message, header included (T-0520 made it 2,048 from 512, for
    /// the client block).
    public static final int MAX_MESSAGE_LENGTH = 2048;

    /// The longest output-stream record, header included (T-0266; T-0511 made it 1,048 from 1,024,
    /// for the longer header): a market-data record holds a book
    /// snapshot of `market.matching.book-changed-max-depth` levels a side, or a delta of
    /// `market.market-data.incremental.max-delta-entries` entries.
    public static final int MAX_RECORD_LENGTH = 1048;

    private static final int VERSION_SHIFT = 24;
    private static final int KIND_MASK = (1 << VERSION_SHIFT) - 1;

    private ClusterProtocol() {
    }

    /// T-0616: whether a kind is one that every shard reads alike, whatever its service: the others
    /// ([#COMMAND] among them) are the service's, and so are their lengths.
    ///
    /// @param kind the kind, without its format version
    /// @return whether the shard reads it
    public static boolean isShared(final int kind) {
        return switch (kind) {
            case INCARNATION, FORK, OPEN_EPOCH, REPLAY, ADD_OUTPUT_DESTINATION, ALIVE, SESSION_LOGON, SESSION_LOGOFF,
                    DIGEST -> true;
            default -> false;
        };
    }

    /// T-0614 (ADR 066, section 3): the ingress channel's term length for a service whose longest request
    /// is `maxRequestLength`: the shortest power of two, at least 64 KiB, whose eighth (Aeron's longest
    /// message) holds the request behind the cluster's session header.
    ///
    /// @param maxRequestLength the longest request, header included
    /// @return the term length
    public static int ingressTermLength(final int maxRequestLength) {
        int needed = 8 * (maxRequestLength + io.aeron.cluster.client.AeronCluster.SESSION_HEADER_LENGTH);
        return Math.max(64 * 1024, Integer.highestOneBit(needed - 1) << 1);
    }

    /// T-0520: whether an ingress message of a shared kind ([#isShared]), of at least a header, has a
    /// length that its kind can have. Only lengths are looked at, never a field's value, except the
    /// length that a session entry or an [#ADD_OUTPUT_DESTINATION] states. T-0616: a kind that is not
    /// shared is the service's to check; here it is only held to [#MAX_MESSAGE_LENGTH].
    ///
    /// @param kind the message's kind, without its format version
    /// @param buffer the message
    /// @param offset where the message starts
    /// @param length the message's length, header included
    /// @return whether the shard may read the message's body
    public static boolean wholeEntry(final int kind, final DirectBuffer buffer, final int offset, final int length) {
        int body = length - HEADER_LENGTH;
        if (length > MAX_MESSAGE_LENGTH || body < shortestBody(kind)) {
            return false;
        }
        if (kind == ALIVE || kind == OPEN_EPOCH) {
            return body == shortestBody(kind); // T-0543: these have one length
        }
        if (kind == SESSION_LOGON || kind == SESSION_LOGOFF) {
            int stated = buffer.getShort(offset + HEADER_LENGTH + Integer.BYTES) & 0xFFFF;
            return stated <= MAX_SENDER_LENGTH && body == Integer.BYTES + Short.BYTES + stated;
        }
        if (kind == ADD_OUTPUT_DESTINATION) {
            int stated = buffer.getInt(offset + HEADER_LENGTH);
            return stated >= 0 && body - Integer.BYTES >= stated;
        }
        return true;
    }

    /// The shortest body of a shared ingress kind: what the shard reads of it at fixed offsets.
    ///
    /// @param kind the kind
    /// @return the length; 0 for a kind with no body, and for one that is not shared
    static int shortestBody(final int kind) {
        return switch (kind) {
            case FORK, REPLAY -> 16;
            case INCARNATION -> 8;
            case OPEN_EPOCH -> 16; // T-0588: the asker's token, then the lease token
            case SESSION_LOGON, SESSION_LOGOFF -> Integer.BYTES + Short.BYTES;
            case ADD_OUTPUT_DESTINATION -> 4;
            default -> 0;
        };
    }

    /// A kind with this release's format version, as it is written.
    ///
    /// @param kind the kind
    /// @return the value of the kind field
    public static int versioned(final int kind) {
        return FORMAT_VERSION << VERSION_SHIFT | kind;
    }

    /// The format version of a kind field.
    ///
    /// @param kindField the value read
    /// @return the version, 0 for a release before T-0511
    public static int versionOf(final int kindField) {
        return kindField >>> VERSION_SHIFT;
    }

    /// The kind of a kind field, without its format version.
    ///
    /// @param kindField the value read
    /// @return the kind
    public static int kindOf(final int kindField) {
        return kindField & KIND_MASK;
    }
}
