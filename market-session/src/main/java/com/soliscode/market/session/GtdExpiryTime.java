/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.TradingDates;

/// T-0230 — when a good-till-date order expires, from its `ExpireDate (432)` and
/// `ExpireTime (126)`.
///
///   - With an `ExpireTime` (a FIX UTC timestamp, `YYYYMMDD-HH:MM:SS[.sss]`): at that instant.
///   - With only an `ExpireDate` (`YYYYMMDD`): at the end of that trading day's session where the
///     instrument's trading dates are known (T-0291), otherwise at the end of that day in the
///     venue's time zone, that is, at midnight starting the next day.
///
/// Thread safety: stateless.
final class GtdExpiryTime {

    /// The expiry of an order that names none, or one that cannot be read: already past, so the
    /// pre-trade check rejects the order (F-004 Rule T-4).
    static final long INVALID = 1L;

    private GtdExpiryTime() {
    }

    /// Returns the expiry in epoch milliseconds.
    ///
    /// @param expireDate `ExpireDate (432)`, or empty
    /// @param expireTime `ExpireTime (126)`, or empty
    /// @param venueZone the venue's time zone
    /// @return the expiry, or [#INVALID] if neither field gives a readable time
    static long epochMillis(final CharSequence expireDate, final CharSequence expireTime, final ZoneId venueZone) {
        return epochMillis(expireDate, expireTime, venueZone, null, -1);
    }

    /// T-0291: as [#epochMillis(CharSequence, CharSequence, ZoneId)], but an order with only an
    /// `ExpireDate` that is a trading day of the instrument expires at the end of that trading
    /// day's session: for a session that opens the evening before its date, the session of that
    /// date, not midnight. A date that is not a trading day expires at the end of the day.
    ///
    /// @param expireDate `ExpireDate (432)`, or empty
    /// @param expireTime `ExpireTime (126)`, or empty
    /// @param venueZone the venue's time zone
    /// @param tradingDates the instruments' trading dates, or `null`
    /// @param instrumentId the order's instrument
    /// @return the expiry, or [#INVALID] if neither field gives a readable time
    static long epochMillis(final CharSequence expireDate, final CharSequence expireTime, final ZoneId venueZone,
            final @Nullable TradingDates tradingDates, final int instrumentId) {
        if (expireTime.length() == 0 && expireDate.length() == 8 && tradingDates != null) {
            try {
                Instant end = tradingDates.sessionEnd(instrumentId, date(expireDate, 0));
                if (end != null) {
                    return end.toEpochMilli();
                }
            } catch (final DateTimeException | NumberFormatException e) {
                return INVALID;
            }
        }
        return midnightOrTimestamp(expireDate, expireTime, venueZone);
    }

    private static long midnightOrTimestamp(final CharSequence expireDate, final CharSequence expireTime,
            final ZoneId venueZone) {
        try {
            if (expireTime.length() > 0) {
                return utcTimestamp(expireTime);
            }
            if (expireDate.length() == 8) {
                return date(expireDate, 0).plusDays(1).atStartOfDay(venueZone).toInstant().toEpochMilli();
            }
        } catch (final DateTimeException | NumberFormatException e) {
            return INVALID;
        }
        return INVALID;
    }

    /// T-0236 — the latest expiry a good-till-date order may carry under a `max-gtd-days` limit:
    /// the end of the day `maxDays` calendar days after today, in the venue's time zone.
    ///
    /// @param nowMillis the venue time, in epoch milliseconds
    /// @param maxDays how many calendar days ahead an expiry may fall
    /// @param venueZone the venue's time zone
    /// @return the latest allowed expiry, in epoch milliseconds
    static long latestAllowed(final long nowMillis, final int maxDays, final ZoneId venueZone) {
        return startOfDay(nowMillis, maxDays + 1, venueZone);
    }

    /// T-0236 — midnight starting the day `daysAhead` days after the day of `nowMillis`, in the
    /// venue's time zone.
    ///
    /// @param nowMillis a time, in epoch milliseconds
    /// @param daysAhead days after that time's day
    /// @param venueZone the venue's time zone
    /// @return the start of that day, in epoch milliseconds
    static long startOfDay(final long nowMillis, final int daysAhead, final ZoneId venueZone) {
        return Instant.ofEpochMilli(nowMillis).atZone(venueZone).toLocalDate().plusDays(daysAhead)
                .atStartOfDay(venueZone).toInstant().toEpochMilli();
    }

    /// T-0303: a FIX UTCTimestamp (`YYYYMMDD-HH:MM:SS[.sss]`) as epoch milliseconds, or -1 when it
    /// is not one (ExpireTime 126 on a QuoteRequest, ValidUntilTime 62 on a Quote).
    ///
    /// @param text the field's value
    /// @return epoch milliseconds, or -1
    static long utcMillis(final CharSequence text) {
        try {
            long millis = utcTimestamp(text);
            return millis == INVALID ? -1L : millis;
        } catch (final RuntimeException e) {
            return -1L;
        }
    }

    private static long utcTimestamp(final CharSequence text) {
        // YYYYMMDD-HH:MM:SS or YYYYMMDD-HH:MM:SS.sss
        if (text.length() < 17 || text.charAt(8) != '-' || text.charAt(11) != ':' || text.charAt(14) != ':') {
            return INVALID;
        }
        int millis = 0;
        if (text.length() > 17) {
            if (text.charAt(17) != '.' || text.length() < 21) {
                return INVALID;
            }
            millis = digits(text, 18, 3);
        }
        LocalDateTime time = date(text, 0).atTime(digits(text, 9, 2), digits(text, 12, 2), digits(text, 15, 2),
                millis * 1_000_000);
        return time.toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    private static LocalDate date(final CharSequence text, final int at) {
        return LocalDate.of(digits(text, at, 4), digits(text, at + 4, 2), digits(text, at + 6, 2));
    }

    private static int digits(final CharSequence text, final int from, final int count) {
        int value = 0;
        for (int i = from; i < from + count; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                throw new NumberFormatException("not a digit at " + i);
            }
            value = value * 10 + (c - '0');
        }
        return value;
    }
}
