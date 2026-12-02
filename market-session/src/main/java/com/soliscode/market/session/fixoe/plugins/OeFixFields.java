/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins;

import java.nio.charset.StandardCharsets;

import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.VenueIds;

/// How the order-entry dialects write a field's bytes (T-0182): text, numbers, prices, timestamps and
/// the instrument's reference fields, which are the same in FIX 4.4 and FIX 5.0 SP2. Each dialect
/// has its own tags, codes and field order. Nothing here checks the buffer's size: each message
/// reserves enough before its first field. Nothing allocates.
///
/// Thread safety: stateless.
public final class OeFixFields {

    private static final byte SOH = 0x01;
    private static final int PRICE_DECIMALS = PriceScale.DECIMALS;
    private static final byte[] T_SECURITY_ID = bytes("48=");
    private static final byte[] T_SECURITY_ID_SOURCE = bytes("22=");
    private static final byte[] T_SECURITY_TYPE = bytes("167=");
    private static final byte[] T_MATURITY_DATE = bytes("541=");
    private static final byte[] T_ISSUE_DATE = bytes("225=");
    private static final byte[] T_COUPON_RATE = bytes("223=");
    private static final long[] POW10 = {1L, 10L, 100L, 1_000L, 10_000L, 100_000L, 1_000_000L, 10_000_000L,
        100_000_000L, 1_000_000_000L};

    private OeFixFields() {
    }

    /// Feature 041: writes the Instrument component's reference fields, in the component's order.
    ///
    /// @param out the buffer
    /// @param posIn where to write
    /// @param r the instrument's reference fields
    /// @return the position after them
    public static int instrumentReference(final byte[] out, final int posIn, final InstrumentReference r) {
        int p = posIn;
        if (r.securityId() != null && r.securityIdSource() != null) {
            p = tagText(out, p, T_SECURITY_ID, r.securityId());
            p = tagText(out, p, T_SECURITY_ID_SOURCE, r.securityIdSource().fixValue());
        }
        if (r.securityType() != null) {
            p = tagText(out, p, T_SECURITY_TYPE, r.securityType());
        }
        if (r.fixMaturityDate() != null) {
            p = tagText(out, p, T_MATURITY_DATE, r.fixMaturityDate());
        }
        if (r.fixIssueDate() != null) {
            p = tagText(out, p, T_ISSUE_DATE, r.fixIssueDate());
        }
        if (r.couponRate() != null) {
            // At most 9 decimals (validated), so it is exact at the price scale.
            p = tagDecimal(out, p, T_COUPON_RATE, r.couponMantissa() * POW10[PRICE_DECIMALS - r.couponScale()]);
        }
        return p;
    }

    /// Returns the most bytes [#instrumentReference] writes.
    ///
    /// @param r the instrument's reference fields
    /// @return the bytes to reserve
    public static int referenceLength(final InstrumentReference r) {
        if (r.isEmpty()) {
            return 0;
        }
        return (r.securityId() != null ? r.securityId().length() : 0)
                + (r.securityType() != null ? r.securityType().length() : 0) + 64;
    }

    /// Writes a whole field and its separator.
    ///
    /// @param out the buffer
    /// @param posIn where to write
    /// @param content the field, its tag and value
    /// @return the position after it
    public static int field(final byte[] out, final int posIn, final byte[] content) {
        int p = posIn;
        System.arraycopy(content, 0, out, p, content.length);
        p += content.length;
        out[p++] = SOH;
        return p;
    }

    /// Writes a field of one character.
    ///
    /// @param out the buffer
    /// @param posIn where to write
    /// @param tag the tag and `=`
    /// @param c the value
    /// @return the position after it
    public static int tagChar(final byte[] out, final int posIn, final byte[] tag, final char c) {
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        out[p++] = (byte) c;
        out[p++] = SOH;
        return p;
    }

    /// Writes a whole number.
    ///
    /// @param out the buffer
    /// @param posIn where to write
    /// @param tag the tag and `=`
    /// @param value the value
    /// @return the position after it
    public static int tagLong(final byte[] out, final int posIn, final byte[] tag, final long value) {
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        p = writeLong(out, p, value);
        out[p++] = SOH;
        return p;
    }

    /// Writes a book trade's id (T-0511): the 22 characters of [VenueIds#tradeId] where the trade
    /// has a log incarnation, the fill id's decimal where it has none.
    ///
    /// @param out the buffer
    /// @param posIn where to write
    /// @param tag the tag and `=`
    /// @param tradeIncarnation the trade's log incarnation, or 0
    /// @param tradeNumber the trade's number (its fill id)
    /// @return the position after the field
    public static int tagTradeId(final byte[] out, final int posIn, final byte[] tag, final long tradeIncarnation,
            final long tradeNumber) {
        if (tradeIncarnation == 0L) {
            return tagLong(out, posIn, tag, tradeNumber);
        }
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        p += VenueIds.putTradeId(out, p, tradeIncarnation, tradeNumber);
        out[p++] = SOH;
        return p;
    }

    /// Writes a text field, or nothing when the value is empty (Artio's generated encoders omit
    /// an optional string field of length zero).
    ///
    /// @param out the buffer
    /// @param posIn where to write
    /// @param tag the tag and `=`
    /// @param value the value
    /// @return the position after it
    public static int tagText(final byte[] out, final int posIn, final byte[] tag,
                               final CharSequence value) {
        final int n = value.length();
        if (n == 0) {
            return posIn;
        }
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        for (int i = 0; i < n; i++) {
            out[p++] = (byte) value.charAt(i);
        }
        out[p++] = SOH;
        return p;
    }

    /// Writes a price ([PriceScale]) as a decimal with no trailing zeros.
    ///
    /// @param out the buffer
    /// @param posIn where to write
    /// @param tag the tag and `=`
    /// @param scaledValue the price
    /// @return the position after it
    public static int tagDecimal(final byte[] out, final int posIn, final byte[] tag,
                                  final long scaledValue) {
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        long v = scaledValue;
        if (v < 0) {
            out[p++] = (byte) '-';
            v = -v;
        }
        int decimals = PRICE_DECIMALS;
        long divisor = PriceScale.UNIT;
        p = writeLong(out, p, v / divisor);
        long fraction = v % divisor;
        if (fraction != 0) {
            out[p++] = (byte) '.';
            while (decimals > 0 && fraction != 0) {
                divisor /= 10;
                out[p++] = (byte) ('0' + (int) (fraction / divisor));
                fraction %= divisor;
                decimals--;
            }
        }
        out[p++] = SOH;
        return p;
    }

    /// Writes `YYYYMMDD-HH:MM:SS.sss` (UTC) from epoch milliseconds.
    ///
    /// @param out the buffer
    /// @param posIn where to write
    /// @param tag the tag and `=`
    /// @param epochMillis the time
    /// @return the position after it
    public static int tagTimestamp(final byte[] out, final int posIn, final byte[] tag,
                                    final long epochMillis) {
        int p = posIn;
        System.arraycopy(tag, 0, out, p, tag.length);
        p += tag.length;
        final long days = Math.floorDiv(epochMillis, 86_400_000L);
        final int millisOfDay = (int) Math.floorMod(epochMillis, 86_400_000L);
        // Civil date from the day count (Howard Hinnant's algorithm), proleptic Gregorian.
        final long z = days + 719_468L;
        final long era = Math.floorDiv(z, 146_097L);
        final int dayOfEra = (int) (z - era * 146_097L);
        final int yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365;
        final int dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100);
        final int monthIndex = (5 * dayOfYear + 2) / 153;
        final int day = dayOfYear - (153 * monthIndex + 2) / 5 + 1;
        final int month = monthIndex < 10 ? monthIndex + 3 : monthIndex - 9;
        final int year = (int) (yearOfEra + era * 400) + (month <= 2 ? 1 : 0);
        p = digits(out, p, year, 4);
        p = digits(out, p, month, 2);
        p = digits(out, p, day, 2);
        out[p++] = (byte) '-';
        p = digits(out, p, millisOfDay / 3_600_000, 2);
        out[p++] = (byte) ':';
        p = digits(out, p, millisOfDay / 60_000 % 60, 2);
        out[p++] = (byte) ':';
        p = digits(out, p, millisOfDay / 1000 % 60, 2);
        out[p++] = (byte) '.';
        p = digits(out, p, millisOfDay % 1000, 3);
        out[p++] = SOH;
        return p;
    }

    private static int digits(final byte[] out, final int posIn, final int value, final int width) {
        int v = value;
        for (int i = width - 1; i >= 0; i--) {
            out[posIn + i] = (byte) ('0' + v % 10);
            v /= 10;
        }
        return posIn + width;
    }

    private static int writeLong(final byte[] out, final int posIn, final long value) {
        int p = posIn;
        long v = value;
        if (v < 0) {
            out[p++] = (byte) '-';
            v = -v;
        }
        if (v == 0) {
            out[p++] = (byte) '0';
            return p;
        }
        int count = 0;
        for (long t = v; t > 0; t /= 10) {
            count++;
        }
        int end = p + count;
        for (long t = v; t > 0; t /= 10) {
            out[--end] = (byte) ('0' + (int) (t % 10));
        }
        return p + count;
    }

    /// Returns a tag, or a whole field, as bytes.
    ///
    /// @param s the text
    /// @return its ASCII bytes
    public static byte[] bytes(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }
}
