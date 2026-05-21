package com.soliscode.market.marketdata.fixmd.plugins.fix44standard;

/// Allocation-free helpers for writing `tag=value\x01` pairs to a `byte[]`.
///
/// All methods return the post-write offset so callers chain them positionally.
/// No bounds checks — the dispatcher pre-allocates a per-plugin body buffer
/// sized to `PluginManifest.maxBodyBytes()` (default 8 KB) so the call site is
/// responsible for not overflowing.
final class FixTagWriter {

    static final byte SOH = 0x01;

    private FixTagWriter() { }

    /// Writes a `tag=` prefix. Returns the post-write offset.
    static int writeTag(final byte[] buf, final int offset, final int tag) {
        int pos = writeUint(buf, offset, tag);
        buf[pos] = '=';
        return pos + 1;
    }

    /// Writes a positive integer as ASCII digits. Returns the post-write offset.
    static int writeUint(final byte[] buf, final int offset, final int value) {
        if (value < 0) {
            return writeLong(buf, offset, value);
        }
        int v = value;
        if (v == 0) {
            buf[offset] = '0';
            return offset + 1;
        }
        int start = offset;
        int digits = 0;
        int n = v;
        while (n > 0) {
            digits++;
            n /= 10;
        }
        int pos = start + digits - 1;
        while (v > 0) {
            buf[pos--] = (byte) ('0' + (v % 10));
            v /= 10;
        }
        return start + digits;
    }

    /// Writes a signed `long` as ASCII digits.
    static int writeLong(final byte[] buf, final int offset, final long value) {
        if (value == 0L) {
            buf[offset] = '0';
            return offset + 1;
        }
        long v = value;
        int pos = offset;
        if (v < 0) {
            buf[pos++] = '-';
            v = -v;
        }
        final int digitStart = pos;
        long tmp = v;
        int digits = 0;
        while (tmp > 0) {
            digits++;
            tmp /= 10;
        }
        int writePos = digitStart + digits - 1;
        while (v > 0) {
            buf[writePos--] = (byte) ('0' + (v % 10));
            v /= 10;
        }
        return digitStart + digits;
    }

    /// Writes a FIX fixed-point price (`value × 10_000`) as `int.frac` with no
    /// trailing zeros beyond the fractional digits significant for the value.
    /// Allocates no auxiliary scratch.
    static int writePrice(final byte[] buf, final int offset, final long fixedPoint) {
        final boolean negative = fixedPoint < 0L;
        long abs = negative ? -fixedPoint : fixedPoint;
        int pos = offset;
        if (negative) {
            buf[pos++] = '-';
        }
        final long whole = abs / 10_000L;
        final long frac = abs % 10_000L;
        pos = writeLong(buf, pos, whole);
        if (frac > 0L) {
            buf[pos++] = '.';
            // Always 4-digit fractional part (zero-padded), then strip trailing zeros.
            final int fracStart = pos;
            buf[pos++] = (byte) ('0' + (int) (frac / 1000L));
            buf[pos++] = (byte) ('0' + (int) ((frac / 100L) % 10L));
            buf[pos++] = (byte) ('0' + (int) ((frac / 10L) % 10L));
            buf[pos++] = (byte) ('0' + (int) (frac % 10L));
            while (pos > fracStart + 1 && buf[pos - 1] == '0') {
                pos--;
            }
        }
        return pos;
    }

    /// Writes a `tag=int<SOH>` triple.
    static int writeIntField(final byte[] buf, final int offset, final int tag, final int value) {
        int pos = writeTag(buf, offset, tag);
        pos = writeUint(buf, pos, value);
        buf[pos] = SOH;
        return pos + 1;
    }

    /// Writes a `tag=long<SOH>` triple.
    static int writeLongField(final byte[] buf, final int offset, final int tag, final long value) {
        int pos = writeTag(buf, offset, tag);
        pos = writeLong(buf, pos, value);
        buf[pos] = SOH;
        return pos + 1;
    }

    /// Writes a `tag=price<SOH>` triple.
    static int writePriceField(final byte[] buf, final int offset, final int tag, final long fixedPoint) {
        int pos = writeTag(buf, offset, tag);
        pos = writePrice(buf, pos, fixedPoint);
        buf[pos] = SOH;
        return pos + 1;
    }

    /// Writes a `tag=char<SOH>` triple.
    static int writeCharField(final byte[] buf, final int offset, final int tag, final char value) {
        int pos = writeTag(buf, offset, tag);
        buf[pos] = (byte) value;
        buf[pos + 1] = SOH;
        return pos + 2;
    }

    /// Writes a `tag=string<SOH>` triple. The `value` is interpreted as ASCII.
    static int writeStringField(final byte[] buf, final int offset, final int tag, final CharSequence value) {
        int pos = writeTag(buf, offset, tag);
        final int len = value.length();
        for (int i = 0; i < len; i++) {
            buf[pos + i] = (byte) value.charAt(i);
        }
        pos += len;
        buf[pos] = SOH;
        return pos + 1;
    }

    /// Writes a raw fixed-point price as `tag=value<SOH>` where `value` is the
    /// `long` rendered as a decimal integer (no scaling). Used by plugins whose
    /// wire format treats `MDEntryPx (270)` as the raw fixed-point integer
    /// (e.g. F-026 compatibility, where the receiver knows the implicit ×10,000
    /// scale).
    ///
    /// @param buf    output buffer
    /// @param offset write offset
    /// @param tag    FIX tag number
    /// @param value  raw fixed-point value to render
    /// @return the post-write offset
    static int writeRawLongField(final byte[] buf, final int offset, final int tag, final long value) {
        return writeLongField(buf, offset, tag, value);
    }

    /// Writes a `tag=` followed by raw bytes already in their FIX form (e.g.
    /// pre-encoded MDReqID bytes), then a trailing `<SOH>`.
    static int writeBytesField(final byte[] buf, final int offset, final int tag,
                                final byte[] bytes, final int byteOffset, final int byteLength) {
        int pos = writeTag(buf, offset, tag);
        System.arraycopy(bytes, byteOffset, buf, pos, byteLength);
        pos += byteLength;
        buf[pos] = SOH;
        return pos + 1;
    }
}
