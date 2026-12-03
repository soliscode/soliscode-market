/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

/// T-0539 (ADR 055, section 8) — the messages by which a replica copies another's newest
/// checkpoint. A request goes to the peer's checkpoint endpoint and names where to answer. The
/// answer is "none", "another format version", a checkpoint's heading, or the file in chunks.
///
/// Layouts (native byte order; both ends are this venue's processes): a request is the type, the
/// sender's format version, a correlation id (long), what is asked ([#ASK_HEADING] or [#ASK_FILE]),
/// the count of the checkpoint wanted (long; 0 for the newest's heading), the answer's stream, and
/// the answer's channel as a length and ASCII bytes. Every answer starts with its type and the
/// request's correlation id. [#OTHER_VERSION] adds the peer's version. [#HEADING] and [#CHUNK] add
/// the checkpoint's count and length (longs); a chunk then has its offset (long); both end with a
/// length and that many bytes.
final class CheckpointCopy {

    /// The stream of requests and answers.
    static final int STREAM_ID = 4210;

    static final int REQUEST = 1;
    static final int NONE = 2;
    static final int OTHER_VERSION = 3;
    static final int HEADING = 4;
    static final int CHUNK = 5;

    static final int ASK_HEADING = 1;
    static final int ASK_FILE = 2;

    static final int TYPE_OFFSET = 0;
    static final int VERSION_OFFSET = 4;
    static final int CORRELATION_OFFSET = 8;
    static final int ASK_OFFSET = 16;
    static final int WANTED_OFFSET = 20;
    static final int ANSWER_STREAM_OFFSET = 28;
    static final int ANSWER_CHANNEL_OFFSET = 32;

    /// In an answer: after the type (int, with 4 bytes of padding) and the correlation id.
    static final int ANSWER_BODY_OFFSET = 16;
    static final int COUNT_OFFSET = ANSWER_BODY_OFFSET;
    static final int LENGTH_OFFSET = COUNT_OFFSET + Long.BYTES;
    static final int HEADING_BYTES_OFFSET = LENGTH_OFFSET + Long.BYTES;
    static final int CHUNK_OFFSET_OFFSET = LENGTH_OFFSET + Long.BYTES;
    static final int CHUNK_BYTES_OFFSET = CHUNK_OFFSET_OFFSET + Long.BYTES;

    /// The bytes of the file in one chunk.
    static final int CHUNK_LENGTH = 32 * 1024;

    private CheckpointCopy() {
    }

    /// The channel of an endpoint.
    static String channel(final String endpoint) {
        return "aeron:udp?endpoint=" + endpoint;
    }
}
