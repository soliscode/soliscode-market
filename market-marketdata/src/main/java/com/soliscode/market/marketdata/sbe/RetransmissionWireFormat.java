package com.soliscode.market.marketdata.sbe;

/// Wire-format constants for the F-037 TCP retransmission protocol.
///
/// **Protocol** (one-shot request-reply-close per TCP connection):
///
/// Request frame:
/// ```
///   [4 bytes BE] frame length (everything after this field, in bytes)
///   [1 byte]     formatId length (uint8)
///   [N bytes]    formatId (UTF-8)
///   [1 byte]     channel name length (uint8)
///   [N bytes]    channel name (UTF-8)
///   [8 bytes BE] from-seq (uint64, inclusive)
///   [8 bytes BE] to-seq (uint64, inclusive)
/// ```
///
/// Response: a stream of frames, terminated by `END`:
///
/// `DATA` frame (one per delivered seqNum):
/// ```
///   [4 bytes BE] frame length
///   [1 byte]     frame type = TYPE_DATA (0x01)
///   [8 bytes BE] seqNum
///   [4 bytes BE] payload length
///   [N bytes]    payload bytes (the wire bytes captured by the store —
///                identical to what the plugin published on the live channel)
/// ```
///
/// `ERROR` frame (sent in lieu of DATA when the requested range can't
/// be fully served; the entire reply is then just the ERROR + END):
/// ```
///   [4 bytes BE] frame length
///   [1 byte]     frame type = TYPE_ERROR (0x02)
///   [2 bytes BE] error code (see ERR_* constants)
///   [2 bytes BE] error msg length
///   [N bytes]    error msg (UTF-8)
/// ```
///
/// `END` frame (terminator, always last):
/// ```
///   [4 bytes BE] frame length = 1
///   [1 byte]     frame type = TYPE_END (0x03)
/// ```
///
/// **Endianness.** Big-endian (network order) for the framing fields.
/// The payload bytes themselves are SBE wire bytes (little-endian per
/// F-037 schema Rule WIR-7) — the retransmission service does not
/// reinterpret payload contents, so payload endianness is irrelevant
/// to the framing layer.
///
/// **Why TCP, not Aeron?** Retransmission is a recovery path, not a
/// hot path. TCP is everywhere available; reliable delivery for the
/// recovery handshake removes a category of failure modes (lost
/// retransmission requests). Per Rule REC-3 the service runs on its
/// own thread and does not affect the matching dispatch path.
public final class RetransmissionWireFormat {

    /// Frame type byte values.
    public static final byte TYPE_DATA = 0x01;
    public static final byte TYPE_ERROR = 0x02;
    public static final byte TYPE_END = 0x03;

    /// Error codes. Stable across protocol versions.
    public static final short ERR_GAP_TOO_OLD = 1;
    public static final short ERR_UNKNOWN_FORMAT = 2;
    public static final short ERR_UNKNOWN_CHANNEL = 3;
    public static final short ERR_INVALID_RANGE = 4;
    public static final short ERR_FUTURE = 5;
    public static final short ERR_INTERNAL = 99;

    private RetransmissionWireFormat() {
        // constants only
    }
}
