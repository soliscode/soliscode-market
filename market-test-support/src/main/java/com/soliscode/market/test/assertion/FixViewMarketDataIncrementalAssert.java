package com.soliscode.market.test.assertion;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.assertj.core.api.AbstractAssert;

import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

/// AssertJ assertion for `MarketDataIncrementalRefresh (35=X)` messages
/// captured as [FixView] (the T-0131 Artio-side capture form). The
/// incremental-refresh group structure mirrors the snapshot group with
/// one extra per-entry field: `MDUpdateAction (279)` — typically the
/// leading field of each `NoMDEntries` entry in the FIX 4.4 wire layout
/// produced by the venue's matching engine.
///
/// **Group navigation.** `FixView.getX(tag)` only returns the last
/// occurrence inside repeating groups, so this class scans the raw byte
/// stream looking for `279=<c>` (MDUpdateAction) as the entry delimiter,
/// then captures `269` / `270` / `271` into the current entry until the
/// next `279`. The scan is O(N) over the FIX wire bytes (~30 bytes per
/// delta entry).
///
/// Sibling of [FixViewMarketDataSnapshotAssert] — exposes a parallel
/// fluent API plus `hasAddBidAt`/`hasAddAskAt` shortcuts (action='0')
/// matching the most common assertion shape in
/// `MarketDataIncrementalSystemTest`.
public class FixViewMarketDataIncrementalAssert
        extends AbstractAssert<FixViewMarketDataIncrementalAssert, FixView> {

    /// FIX `MDUpdateAction` value `0` — New entry (i.e. `ADD`). The most
    /// frequent action emitted by the venue on order-add deltas.
    public static final char UPDATE_ACTION_NEW    = '0';
    /// FIX `MDUpdateAction` value `1` — Change (`MODIFY`).
    public static final char UPDATE_ACTION_CHANGE = '1';
    /// FIX `MDUpdateAction` value `2` — Delete.
    public static final char UPDATE_ACTION_DELETE = '2';

    /// FIX `MDEntryType` value `0` — Bid.
    public static final char ENTRY_TYPE_BID = '0';
    /// FIX `MDEntryType` value `1` — Offer / Ask.
    public static final char ENTRY_TYPE_ASK = '1';

    private final List<Entry> entries;

    /// Creates a new assert against the given incremental-refresh view.
    ///
    /// @param actual the captured `35=X` message
    public FixViewMarketDataIncrementalAssert(final FixView actual) {
        super(actual, FixViewMarketDataIncrementalAssert.class);
        this.entries = parseEntries(actual);
    }

    /// Asserts the message's `Symbol (55)` matches the expected value.
    ///
    /// @param expected the expected symbol
    /// @return this assert for chaining
    public FixViewMarketDataIncrementalAssert hasSymbol(final String expected) {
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

    /// Asserts the message contains exactly the expected number of delta
    /// entries, read from the top-level `NoMDEntries (268)` tag.
    ///
    /// @param expected the expected entry count
    /// @return this assert for chaining
    public FixViewMarketDataIncrementalAssert hasEntryCount(final int expected) {
        isNotNull();
        int count = actual.isSetField(FixTags.NO_MD_ENTRIES)
                ? actual.getInt(FixTags.NO_MD_ENTRIES) : 0;
        if (count != expected) {
            failWithMessage("Expected %d delta entries but found %d", expected, count);
        }
        return this;
    }

    /// Asserts at least one delta entry matches the given action / type /
    /// price / size tuple. Used by tests that want a single direct
    /// "ADD a bid at $96.0 / 75" assertion without walking groups.
    ///
    /// @param updateAction `MDUpdateAction (279)` value
    /// @param entryType `MDEntryType (269)` value
    /// @param price `MDEntryPx (270)` expected value
    /// @param size `MDEntrySize (271)` expected value
    /// @return this assert for chaining
    public FixViewMarketDataIncrementalAssert hasEntry(final char updateAction,
                                                       final char entryType,
                                                       final BigDecimal price,
                                                       final BigDecimal size) {
        isNotNull();
        StringBuilder seen = new StringBuilder();
        for (final Entry e : entries) {
            if (seen.length() > 0) {
                seen.append(", ");
            }
            seen.append(describe(e));
            if (e.action == updateAction
                    && e.type == entryType
                    && price.compareTo(e.price) == 0
                    && size.compareTo(e.size) == 0) {
                return this;
            }
        }
        failWithMessage("Expected entry action=%s type=%s price=%s size=%s "
                        + "but not found. Actual entries: [%s]",
                updateAction, entryType, price, size, seen.toString());
        return this;
    }

    /// Shortcut for `hasEntry(UPDATE_ACTION_NEW, ENTRY_TYPE_BID, price, size)`.
    ///
    /// @param price the expected bid price
    /// @param size the expected bid size
    /// @return this assert for chaining
    public FixViewMarketDataIncrementalAssert hasAddBidAt(final BigDecimal price, final BigDecimal size) {
        return hasEntry(UPDATE_ACTION_NEW, ENTRY_TYPE_BID, price, size);
    }

    /// Shortcut for `hasEntry(UPDATE_ACTION_NEW, ENTRY_TYPE_ASK, price, size)`.
    ///
    /// @param price the expected ask price
    /// @param size the expected ask size
    /// @return this assert for chaining
    public FixViewMarketDataIncrementalAssert hasAddAskAt(final BigDecimal price, final BigDecimal size) {
        return hasEntry(UPDATE_ACTION_NEW, ENTRY_TYPE_ASK, price, size);
    }

    // --- Internals ---

    private static String describe(final Entry e) {
        String sideLabel = switch (e.type) {
            case ENTRY_TYPE_BID -> "bid";
            case ENTRY_TYPE_ASK -> "ask";
            default -> Character.toString(e.type);
        };
        return "action=" + e.action + " " + sideLabel + "@" + e.price + "x" + e.size;
    }

    private static List<Entry> parseEntries(final FixView view) {
        List<Entry> list = new ArrayList<>();
        if (!(view instanceof ArtioFixView artio)) {
            return list;
        }
        byte[] bytes = artio.bytes();
        // Walk SOH-delimited fields. Each entry begins at `279=<c>`
        // (MDUpdateAction); subsequent 269 / 270 / 271 fields belong
        // to the current entry until the next 279.
        int i = 0;
        Entry current = null;
        while (i < bytes.length) {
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
            if (tag == FixTags.MD_UPDATE_ACTION && valueLength == 1) {
                if (current != null) {
                    list.add(current);
                }
                current = new Entry((char) bytes[valueOffset]);
            } else if (tag == FixTags.MD_ENTRY_TYPE && valueLength == 1 && current != null) {
                current.type = (char) bytes[valueOffset];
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
        final char action;
        char type = '\0';
        BigDecimal price = BigDecimal.ZERO;
        BigDecimal size = BigDecimal.ZERO;

        Entry(final char actionArg) {
            this.action = actionArg;
        }
    }
}
