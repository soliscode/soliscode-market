package com.soliscode.market.test.assertion;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.assertj.core.api.AbstractAssert;

import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

/// AssertJ assertion for `MarketDataSnapshotFullRefresh (35=W)` messages
/// captured as [FixView] (the T-0131 Artio-side capture form). Mirrors
/// {@code MarketDataSnapshotAssert} tag-for-tag — every fluent method matches
/// the QFJ-side signature so tests migrate via a one-line `assertThat`
/// dispatch.
///
/// **Group navigation.** `FixView`'s top-level `getX(tag)` returns the
/// **last** occurrence inside repeating groups (matches QFJ `Message
/// .getString(tag)`). For depth-snapshot tests we need to walk every
/// `NoMDEntries` entry, so this class scans the raw byte stream
/// directly looking for `269=<c>` (MDEntryType), `270=<n>` (MDEntryPx),
/// and `271=<n>` (MDEntrySize) field markers in arrival order. The scan
/// is O(N) over the FIX wire bytes (~200 bytes per depth level — small).
public class FixViewMarketDataSnapshotAssert
        extends AbstractAssert<FixViewMarketDataSnapshotAssert, FixView> {

    private final List<Entry> entries;

    /// Creates an assertion over a captured `MarketDataSnapshotFullRefresh`.
    ///
    /// @param actual the captured snapshot to assert on
    public FixViewMarketDataSnapshotAssert(final FixView actual) {
        super(actual, FixViewMarketDataSnapshotAssert.class);
        this.entries = parseEntries(actual);
    }

    /// Asserts the snapshot's Symbol (tag 55) equals `expected`.
    ///
    /// @param expected the expected symbol
    /// @return this assertion for chaining
    public FixViewMarketDataSnapshotAssert hasSymbol(final String expected) {
        isNotNull();
        if (!actual.isSetField(FixTags.SYMBOL)) {
            failWithMessage("Symbol (tag 55) not found in message");
            return this;
        }
        String actualSymbol = actual.getString(FixTags.SYMBOL);
        if (!expected.equals(actualSymbol)) {
            failWithMessage("Expected Symbol <%s> but was <%s>", expected, actualSymbol);
        }
        return this;
    }

    /// Asserts the snapshot contains exactly `expected` bid levels.
    ///
    /// @param expected the expected number of bid levels
    /// @return this assertion for chaining
    public FixViewMarketDataSnapshotAssert hasBidLevels(final int expected) {
        isNotNull();
        int count = countByType('0');
        if (count != expected) {
            failWithMessage("Expected %d bid levels but found %d", expected, count);
        }
        return this;
    }

    /// Asserts the snapshot contains exactly `expected` ask levels.
    ///
    /// @param expected the expected number of ask levels
    /// @return this assertion for chaining
    public FixViewMarketDataSnapshotAssert hasAskLevels(final int expected) {
        isNotNull();
        int count = countByType('1');
        if (count != expected) {
            failWithMessage("Expected %d ask levels but found %d", expected, count);
        }
        return this;
    }

    /// Asserts the snapshot has a bid entry at the given price and size.
    ///
    /// @param price the expected bid price
    /// @param size the expected bid size
    /// @return this assertion for chaining
    public FixViewMarketDataSnapshotAssert hasBidAtPrice(final BigDecimal price, final BigDecimal size) {
        return hasEntryAtPrice('0', price, size);
    }

    /// Asserts the snapshot has an ask entry at the given price and size.
    ///
    /// @param price the expected ask price
    /// @param size the expected ask size
    /// @return this assertion for chaining
    public FixViewMarketDataSnapshotAssert hasAskAtPrice(final BigDecimal price, final BigDecimal size) {
        return hasEntryAtPrice('1', price, size);
    }

    /// Asserts the snapshot has no bid or ask levels.
    ///
    /// @return this assertion for chaining
    public FixViewMarketDataSnapshotAssert hasEmptyBook() {
        return hasBidLevels(0).hasAskLevels(0);
    }

    /// Asserts the snapshot's `NoMDEntries` (tag 268) equals `expected`.
    ///
    /// @param expected the expected total number of entries
    /// @return this assertion for chaining
    public FixViewMarketDataSnapshotAssert hasTotalLevels(final int expected) {
        isNotNull();
        int count = actual.isSetField(FixTags.NO_MD_ENTRIES) ? actual.getInt(FixTags.NO_MD_ENTRIES) : 0;
        if (count != expected) {
            failWithMessage("Expected %d total levels but found %d", expected, count);
        }
        return this;
    }

    // --- Internals ---

    private int countByType(final char type) {
        int count = 0;
        for (final Entry e : entries) {
            if (e.type == type) {
                count++;
            }
        }
        return count;
    }

    private FixViewMarketDataSnapshotAssert hasEntryAtPrice(final char type,
                                                              final BigDecimal price,
                                                              final BigDecimal size) {
        isNotNull();
        StringBuilder seen = new StringBuilder();
        for (final Entry e : entries) {
            if (seen.length() > 0) {
                seen.append(", ");
            }
            seen.append(e.type == '0' ? "bid" : e.type == '1' ? "ask" : Character.toString(e.type))
                .append("@").append(e.price).append("x").append(e.size);
            if (e.type == type
                    && price.compareTo(e.price) == 0
                    && size.compareTo(e.size) == 0) {
                return this;
            }
        }
        failWithMessage("Expected %s entry at price=%s size=%s but not found. Actual entries: [%s]",
                type == '0' ? "bid" : "ask", price, size, seen.toString());
        return this;
    }

    private static List<Entry> parseEntries(final FixView view) {
        List<Entry> list = new ArrayList<>();
        if (!(view instanceof ArtioFixView artio)) {
            return list;
        }
        byte[] bytes = artio.bytes();
        // Walk through SOH-delimited fields; when we see a 269=<c>, start a
        // new entry; the entry closes when the next 269 is seen or the
        // message ends. 270 (price) and 271 (size) are captured into the
        // current entry.
        int i = 0;
        Entry current = null;
        while (i < bytes.length) {
            // parse one field: tag '=' value SOH
            int eq = -1;
            for (int j = i; j < bytes.length; j++) {
                if (bytes[j] == '=') {
                    eq = j;
                    break;
                }
                if (bytes[j] == 0x01) {
                    break;
                }
            }
            if (eq < 0) {
                break;
            }
            int soh = -1;
            for (int j = eq + 1; j < bytes.length; j++) {
                if (bytes[j] == 0x01) {
                    soh = j;
                    break;
                }
            }
            if (soh < 0) {
                break;
            }
            int tag = parseInt(bytes, i, eq);
            int valueOffset = eq + 1;
            int valueLength = soh - valueOffset;
            if (tag == FixTags.MD_ENTRY_TYPE && valueLength == 1) {
                if (current != null) {
                    list.add(current);
                }
                current = new Entry((char) bytes[valueOffset]);
            } else if (tag == FixTags.MD_ENTRY_PX && current != null) {
                current.price = new BigDecimal(
                        new String(bytes, valueOffset, valueLength, StandardCharsets.US_ASCII));
            } else if (tag == FixTags.MD_ENTRY_SIZE && current != null) {
                current.size = new BigDecimal(
                        new String(bytes, valueOffset, valueLength, StandardCharsets.US_ASCII));
            }
            i = soh + 1;
        }
        if (current != null) {
            list.add(current);
        }
        return list;
    }

    private static int parseInt(final byte[] bytes, final int from, final int toExclusive) {
        int value = 0;
        for (int i = from; i < toExclusive; i++) {
            byte b = bytes[i];
            if (b < '0' || b > '9') {
                return -1;
            }
            value = value * 10 + (b - '0');
        }
        return value;
    }

    private static final class Entry {
        final char type;
        BigDecimal price = BigDecimal.ZERO;
        BigDecimal size = BigDecimal.ZERO;

        Entry(final char typeArg) {
            this.type = typeArg;
        }
    }
}
