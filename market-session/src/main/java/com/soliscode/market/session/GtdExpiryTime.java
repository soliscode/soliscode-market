package com.soliscode.market.session;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/// T-0230 — when a good-till-date order expires, from its `ExpireDate (432)` and
/// `ExpireTime (126)`.
///
///   - With an `ExpireTime` (a FIX UTC timestamp, `YYYYMMDD-HH:MM:SS[.sss]`): at that instant.
///   - With only an `ExpireDate` (`YYYYMMDD`): at the end of that day in the venue's time zone,
///     that is, at midnight starting the next day.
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
        try {
            if (expireTime.length() > 0) {
                return utcTimestamp(expireTime);
            }
            if (expireDate.length() == 8) {
                return date(expireDate, 0).plusDays(1).atStartOfDay(venueZone).toInstant().toEpochMilli();
            }
        } catch (DateTimeException | NumberFormatException e) {
            return INVALID;
        }
        return INVALID;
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
