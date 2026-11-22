/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.admin;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.jspecify.annotations.Nullable;

/// Binary codec for admin broadcast records.
///
/// Each record has a 4-byte magic, 1-byte version, 1-byte command type,
/// 2-byte reserved, 8-byte correlationId, 8-byte wallClockNanos, and
/// then uint16-length-prefixed UTF-8 strings for principalName,
/// principalRoles (comma-joined), and reason, followed by a uint16
/// entry count and per-entry `{keyName:varStr, typeTag:uint8, value:varBytes}`.
///
/// The format is deliberately hand-coded rather than SBE: it carries
/// variable-length payloads that SBE's generated flyweights don't
/// express cleanly, and the admin broadcast channel is narrow enough
/// that the extra codegen overhead isn't worth it. See ADR 015 and
/// Feature 031 Phase 2 design notes (docs/tech-design/features/031-config-service.md).
///
/// Record layout (little-endian):
/// ```
/// [0]   magic                : uint32 ("MADC" = 0x4344414D LE)
/// [4]   version              : uint8  (currently 2; T-0290: 2 carries prices at the scale of 10^9)
/// [5]   commandType          : uint8  (AdminCommandType wire value)
/// [6]   reserved             : uint16 (zero)
/// [8]   correlationId        : int64
/// [16]  wallClockNanos       : int64
/// [24]  principalNameLength  : uint16
/// [...] principalName        : UTF-8 bytes
/// [...] principalRolesLength : uint16
/// [...] principalRoles       : UTF-8 bytes (comma-separated)
/// [...] reasonLength         : uint16
/// [...] reason               : UTF-8 bytes
/// [...] entryCount           : uint16
/// [...] entries:
///         [...] keyNameLength : uint16
///         [...] keyName       : UTF-8 bytes
///         [...] typeTag       : uint8
///         [...] valueLength   : uint16
///         [...] valueBytes    : bytes (interpreted per typeTag)
/// ```
///
/// Type tag encoding (see `AdminConfigTypeTag`):
/// - 0x01 LONG        — valueBytes = 8 bytes, int64 little-endian
/// - 0x02 INTEGER     — valueBytes = 4 bytes, int32 little-endian
/// - 0x03 BOOLEAN     — valueBytes = 1 byte, 0x00 or 0x01
/// - 0x04 STRING      — valueBytes = UTF-8 bytes
/// - 0x05 ENUM        — valueBytes = UTF-8 bytes (enum constant name)
/// - 0x06 ENTITY_JSON — valueBytes = UTF-8 JSON (Jackson); used for Feature 031
///                      Phase 3b `MembershipService` entity payloads (Firm/Account
///                      and their update DTOs). `keyName` holds the entity id as
///                      a decimal string.
/// - 0x07 DOUBLE      — valueBytes = 8 bytes, IEEE-754 little-endian (T-0161);
///                      carries fractional config values (e.g. OTR max-ratio,
///                      rate-limit warning threshold) cross-process.
/// - 0xFF ABSENT      — valueBytes empty; used for `RESET_CONFIG_TYPED` entries
public final class AdminBroadcastFrame {

    /// Magic bytes "MADC" — Market Admin Direct Command.
    public static final int MAGIC = 0x4344414D;

    /// Current record format version. T-0290 (ADR 046): 2, whose instrument and price payloads are
    /// at the price scale of 10⁹; version 1 records (10⁴) are refused, not misread.
    public static final byte VERSION = 2;

    /// Maximum serialized record size. Any attempt to encode a record
    /// larger than this throws `IllegalArgumentException`; any tailer
    /// that reads a frame exceeding this rejects the record.
    public static final int MAX_RECORD_BYTES = 64 * 1024;

    private AdminBroadcastFrame() {}

    /// Numeric type tags embedded in admin broadcast records.
    public static final class TypeTag {
        /// Signed 64-bit little-endian integer value.
        public static final byte LONG        = 0x01;
        /// Signed 32-bit little-endian integer value.
        public static final byte INTEGER     = 0x02;
        /// Single-byte boolean value (non-zero is true).
        public static final byte BOOLEAN     = 0x03;
        /// UTF-8 string value.
        public static final byte STRING      = 0x04;
        /// UTF-8 enum-constant name value.
        public static final byte ENUM        = 0x05;
        /// UTF-8 JSON entity payload value.
        public static final byte ENTITY_JSON = 0x06;
        /// IEEE-754 little-endian double value.
        public static final byte DOUBLE      = 0x07;
        /// Sentinel marking a reset (no value present).
        public static final byte ABSENT      = (byte) 0xFF;

        private TypeTag() {}
    }

    /// Decoded entry: key name, type tag, and raw value bytes. The value
    /// bytes are interpreted per the `typeTag` per `AdminBroadcastFrame`
    /// contract; helpers `asLong`, `asInteger`, `asBoolean`, `asString`
    /// convert.
    ///
    /// Modelled as a final class (not a `record`) because the payload includes
    /// a `byte[]` and record-component arrays compare by reference identity —
    /// callers never rely on `Entry.equals` / `hashCode`, so explicit
    /// content-based identity isn't worth synthesising.
    public static final class Entry {

        private final String keyName;
        private final byte typeTag;
        private final byte[] valueBytes;

        /// Creates an entry from its key name, type tag, and raw value bytes.
        /// The value-bytes reference is retained without copying.
        ///
        /// @param keyNameArg the entry key name
        /// @param typeTagArg the `TypeTag` value describing the value encoding
        /// @param valueBytesArg the raw value bytes (interpreted per the tag)
        public Entry(final String keyNameArg, final byte typeTagArg, final byte[] valueBytesArg) {
            this.keyName = keyNameArg;
            this.typeTag = typeTagArg;
            this.valueBytes = valueBytesArg;
        }

        /// Returns the entry key name.
        ///
        /// @return the entry key name
        public String keyName() {
            return keyName;
        }

        /// Returns the `TypeTag` value describing how the value bytes are encoded.
        ///
        /// @return the type tag
        public byte typeTag() {
            return typeTag;
        }

        /// Returns the raw value bytes. The reference is shared with the
        /// caller; consumers MUST treat the contents as immutable.
        ///
        /// @return the raw value bytes
        public byte[] valueBytes() {
            return valueBytes;
        }

        /// Returns the entry value as a `Long` for `TypeTag.LONG`.
        /// Throws `IllegalStateException` if the tag is different.
        ///
        /// @return the decoded little-endian 64-bit value
        public long asLong() {
            if (typeTag != TypeTag.LONG) {
                throw new IllegalStateException("entry is not LONG: tag=" + typeTag);
            }
            if (valueBytes.length != 8) {
                throw new IllegalStateException("LONG entry length != 8: " + valueBytes.length);
            }
            return ByteBuffer.wrap(valueBytes).order(ByteOrder.LITTLE_ENDIAN).getLong();
        }

        /// Returns the entry value as an `Integer` for `TypeTag.INTEGER`.
        /// Throws `IllegalStateException` if the tag is different.
        ///
        /// @return the decoded little-endian 32-bit value
        public int asInteger() {
            if (typeTag != TypeTag.INTEGER) {
                throw new IllegalStateException("entry is not INTEGER: tag=" + typeTag);
            }
            if (valueBytes.length != 4) {
                throw new IllegalStateException("INTEGER entry length != 4: " + valueBytes.length);
            }
            return ByteBuffer.wrap(valueBytes).order(ByteOrder.LITTLE_ENDIAN).getInt();
        }

        /// Returns the entry value as a `double` for `TypeTag.DOUBLE`.
        /// Throws `IllegalStateException` if the tag is different.
        ///
        /// @return the decoded little-endian IEEE-754 double value
        public double asDouble() {
            if (typeTag != TypeTag.DOUBLE) {
                throw new IllegalStateException("entry is not DOUBLE: tag=" + typeTag);
            }
            if (valueBytes.length != 8) {
                throw new IllegalStateException("DOUBLE entry length != 8: " + valueBytes.length);
            }
            return ByteBuffer.wrap(valueBytes).order(ByteOrder.LITTLE_ENDIAN).getDouble();
        }

        /// Returns the entry value as a `Boolean` for `TypeTag.BOOLEAN`.
        /// Throws `IllegalStateException` if the tag is different.
        ///
        /// @return true if the single value byte is non-zero
        public boolean asBoolean() {
            if (typeTag != TypeTag.BOOLEAN) {
                throw new IllegalStateException("entry is not BOOLEAN: tag=" + typeTag);
            }
            if (valueBytes.length != 1) {
                throw new IllegalStateException("BOOLEAN entry length != 1: " + valueBytes.length);
            }
            return valueBytes[0] != 0;
        }

        /// Returns the entry value as a UTF-8 string for `TypeTag.STRING`
        /// or `TypeTag.ENUM`.
        ///
        /// @return the value bytes decoded as a UTF-8 string
        public String asString() {
            if (typeTag != TypeTag.STRING && typeTag != TypeTag.ENUM) {
                throw new IllegalStateException("entry is not STRING/ENUM: tag=" + typeTag);
            }
            return new String(valueBytes, StandardCharsets.UTF_8);
        }

        /// Returns the JSON payload as a UTF-8 string for `TypeTag.ENTITY_JSON`.
        /// Caller is responsible for Jackson deserialization into the target
        /// record (`Firm`, `Account`, `FirmUpdate`, `AccountUpdate`).
        ///
        /// @return the JSON payload decoded as a UTF-8 string
        public String asEntityJson() {
            if (typeTag != TypeTag.ENTITY_JSON) {
                throw new IllegalStateException("entry is not ENTITY_JSON: tag=" + typeTag);
            }
            return new String(valueBytes, StandardCharsets.UTF_8);
        }

        /// Returns true if the entry represents a reset (no value).
        ///
        /// @return true if the type tag is `TypeTag.ABSENT`
        public boolean isAbsent() {
            return typeTag == TypeTag.ABSENT;
        }
    }

    /// Decoded admin broadcast record — all header fields plus the list
    /// of entries.
    ///
    /// @param commandType the `AdminCommandType` wire value
    /// @param correlationId monotonic correlation id assigned at ingress
    /// @param wallClockNanos wall-clock timestamp (nanoseconds) captured at ingress
    /// @param principalName the actor name (short form)
    /// @param principalRoles the actor's roles
    /// @param reason the mandatory why-string
    /// @param entries the typed-update entries carried by the record
    public record Decoded(
            byte commandType,
            long correlationId,
            long wallClockNanos,
            String principalName,
            List<String> principalRoles,
            String reason,
            List<Entry> entries) {}

    /// Encodes a record into the given buffer starting at offset 0.
    /// Returns the number of bytes written.
    ///
    /// @param dst destination buffer (must have capacity for the record)
    /// @param commandType the `AdminCommandType` wire value
    /// @param correlationId monotonic correlation id
    /// @param wallClockNanos `System.currentTimeMillis() * 1_000_000` at ingress
    /// @param principalName the actor name (short form)
    /// @param principalRoles the actor's roles
    /// @param reason the mandatory why-string
    /// @param entries one or more typed-update entries
    /// @return bytes written
    public static int encode(
            final byte[] dst,
            final byte commandType,
            final long correlationId,
            final long wallClockNanos,
            final String principalName,
            final List<String> principalRoles,
            final String reason,
            final List<Entry> entries) {
        checkEncodeArgs(dst, entries);
        String rolesJoined = String.join(",", principalRoles == null
                ? Collections.emptyList() : principalRoles);
        byte[] principalNameBytes = utf8OrEmpty(principalName);
        byte[] rolesBytes = rolesJoined.getBytes(StandardCharsets.UTF_8);
        byte[] reasonBytes = utf8OrEmpty(reason);

        ByteBuffer buf = ByteBuffer.wrap(dst).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(MAGIC);
        buf.put(VERSION);
        buf.put(commandType);
        buf.putShort((short) 0);
        buf.putLong(correlationId);
        buf.putLong(wallClockNanos);
        putVarStr(buf, principalNameBytes);
        putVarStr(buf, rolesBytes);
        putVarStr(buf, reasonBytes);
        buf.putShort((short) entries.size());
        for (final Entry e : entries) {
            putEntry(buf, e);
        }
        int written = buf.position();
        if (written > MAX_RECORD_BYTES) {
            throw new IllegalArgumentException(
                    "record too large: " + written + " > " + MAX_RECORD_BYTES);
        }
        return written;
    }

    private static void checkEncodeArgs(final byte[] dst, final List<Entry> entries) {
        if (dst == null) {
            throw new IllegalArgumentException("dst is required");
        }
        if (entries == null || entries.isEmpty()) {
            throw new IllegalArgumentException("entries must not be empty");
        }
        if (entries.size() > 0xFFFF) {
            throw new IllegalArgumentException("too many entries: " + entries.size());
        }
    }

    private static byte[] utf8OrEmpty(final String s) {
        return s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8);
    }

    private static void putEntry(final ByteBuffer buf, final Entry e) {
        byte[] keyBytes = e.keyName().getBytes(StandardCharsets.UTF_8);
        putVarStr(buf, keyBytes);
        buf.put(e.typeTag());
        byte[] valBytes = e.valueBytes() != null ? e.valueBytes() : new byte[0];
        if (valBytes.length > 0xFFFF) {
            throw new IllegalArgumentException(
                    "entry value too large: " + valBytes.length);
        }
        buf.putShort((short) valBytes.length);
        buf.put(valBytes);
    }

    /// Decodes a record from the given buffer, validating magic + version.
    /// Throws `IllegalArgumentException` on any structural violation.
    ///
    /// @param src source buffer
    /// @param offset start offset
    /// @param length record length
    /// @return the decoded record
    public static Decoded decode(final byte[] src, final int offset, final int length) {
        if (src == null) {
            throw new IllegalArgumentException("src is required");
        }
        if (length > MAX_RECORD_BYTES) {
            throw new IllegalArgumentException(
                    "record too large: " + length + " > " + MAX_RECORD_BYTES);
        }
        if (length < 26) {
            throw new IllegalArgumentException(
                    "record too small: " + length);
        }
        ByteBuffer buf = ByteBuffer.wrap(src, offset, length).order(ByteOrder.LITTLE_ENDIAN);
        int magic = buf.getInt();
        if (magic != MAGIC) {
            throw new IllegalArgumentException(
                    "bad magic: 0x" + Integer.toHexString(magic));
        }
        byte version = buf.get();
        if (version == 1) {
            throw new IllegalArgumentException("admin broadcast record version 1 holds prices at 4 decimals; the venue"
                    + " now holds them to 9 (ADR 046) and would misread it. Start the admin broadcast channel empty"
                    + " (T-0290)");
        }
        if (version != VERSION) {
            throw new IllegalArgumentException("unsupported version: " + version);
        }
        byte commandType = buf.get();
        buf.getShort(); // reserved
        long correlationId = buf.getLong();
        long wallClockNanos = buf.getLong();
        String principalName = getVarStr(buf);
        String rolesJoined = getVarStr(buf);
        List<String> roles = rolesJoined.isEmpty()
                ? Collections.emptyList()
                : List.of(rolesJoined.split(","));
        String reason = getVarStr(buf);
        int entryCount = buf.getShort() & 0xFFFF;
        List<Entry> entries = new ArrayList<>(entryCount);
        for (int i = 0; i < entryCount; i++) {
            String keyName = getVarStr(buf);
            byte typeTag = buf.get();
            int valLen = buf.getShort() & 0xFFFF;
            byte[] valBytes = new byte[valLen];
            buf.get(valBytes);
            entries.add(new Entry(keyName, typeTag, valBytes));
        }
        return new Decoded(commandType, correlationId, wallClockNanos,
                principalName, roles, reason, entries);
    }

    /// Encodes a long value into an 8-byte little-endian array.
    ///
    /// @param v the long value
    /// @return 8-byte array
    public static byte[] encodeLong(final long v) {
        byte[] out = new byte[8];
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putLong(v);
        return out;
    }

    /// Encodes an integer value into a 4-byte little-endian array.
    ///
    /// @param v the int value
    /// @return 4-byte array
    public static byte[] encodeInteger(final int v) {
        byte[] out = new byte[4];
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putInt(v);
        return out;
    }

    /// Encodes a double into an 8-byte IEEE-754 little-endian array.
    ///
    /// @param v the double value
    /// @return 8-byte array
    public static byte[] encodeDouble(final double v) {
        byte[] out = new byte[8];
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putDouble(v);
        return out;
    }

    /// Encodes a boolean as a single byte.
    ///
    /// @param v the boolean value
    /// @return 1-byte array
    public static byte[] encodeBoolean(final boolean v) {
        return new byte[] { v ? (byte) 1 : (byte) 0 };
    }

    /// Encodes a UTF-8 string as a byte array.
    ///
    /// @param v the string (non-null)
    /// @return UTF-8 bytes
    public static byte[] encodeString(final @Nullable String v) {
        return v == null ? new byte[0] : v.getBytes(StandardCharsets.UTF_8);
    }

    /// Encodes a Jackson-produced JSON document as UTF-8 bytes for a
    /// `TypeTag.ENTITY_JSON` entry. Identical to `encodeString` in body —
    /// exists as a dedicated name so call sites read as entity payloads
    /// rather than opaque strings.
    ///
    /// @param json the JSON document
    /// @return UTF-8 bytes
    public static byte[] encodeEntityJson(final String json) {
        return json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    private static void putVarStr(final ByteBuffer buf, final byte[] bytes) {
        if (bytes.length > 0xFFFF) {
            throw new IllegalArgumentException(
                    "string too long: " + bytes.length);
        }
        buf.putShort((short) bytes.length);
        buf.put(bytes);
    }

    private static String getVarStr(final ByteBuffer buf) {
        int len = buf.getShort() & 0xFFFF;
        byte[] bytes = new byte[len];
        buf.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
