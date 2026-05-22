package com.soliscode.market.test.assertion;

import java.math.BigDecimal;

import org.assertj.core.api.AbstractAssert;

import quickfix.FieldNotFound;
import quickfix.Group;
import quickfix.Message;
import quickfix.field.MDEntryPx;
import quickfix.field.MDEntrySize;
import quickfix.field.MDEntryType;
import quickfix.field.NoMDEntries;
import quickfix.field.Symbol;

/// AssertJ assertion extension for QuickFIX/J MarketDataSnapshotFullRefresh (35=W) messages.
///
/// Provides fluent assertions over book depth snapshots. All assertion methods
/// return `this` for chaining.
public class MarketDataSnapshotAssert
        extends AbstractAssert<MarketDataSnapshotAssert, Message> {

    /// Creates an assertion for the given market data snapshot message.
    ///
    /// @param actual the FIX message to assert on
    public MarketDataSnapshotAssert(final Message actual) {
        super(actual, MarketDataSnapshotAssert.class);
    }

    /// Asserts that the Symbol (tag 55) matches the expected value.
    ///
    /// @param expected the expected symbol string
    /// @return this assertion for chaining
    public MarketDataSnapshotAssert hasSymbol(final String expected) {
        isNotNull();
        try {
            String actual = this.actual.getString(Symbol.FIELD);
            if (!expected.equals(actual)) {
                failWithMessage("Expected Symbol <%s> but was <%s>", expected, actual);
            }
        } catch (FieldNotFound e) {
            failWithMessage("Symbol (tag 55) not found in message");
        }
        return this;
    }

    /// Asserts that the number of bid levels matches the expected count.
    ///
    /// @param expected the expected number of bid price levels
    /// @return this assertion for chaining
    public MarketDataSnapshotAssert hasBidLevels(final int expected) {
        isNotNull();
        int count = countEntriesByType('0'); // MDEntryType.BID
        if (count != expected) {
            failWithMessage("Expected %d bid levels but found %d", expected, count);
        }
        return this;
    }

    /// Asserts that the number of ask levels matches the expected count.
    ///
    /// @param expected the expected number of ask price levels
    /// @return this assertion for chaining
    public MarketDataSnapshotAssert hasAskLevels(final int expected) {
        isNotNull();
        int count = countEntriesByType('1'); // MDEntryType.OFFER
        if (count != expected) {
            failWithMessage("Expected %d ask levels but found %d", expected, count);
        }
        return this;
    }

    /// Asserts that a bid entry exists at the given price and size.
    ///
    /// @param price the expected bid price
    /// @param size the expected bid size
    /// @return this assertion for chaining
    public MarketDataSnapshotAssert hasBidAtPrice(final BigDecimal price, final BigDecimal size) {
        return hasEntryAtPrice('0', price, size);
    }

    /// Asserts that an ask entry exists at the given price and size.
    ///
    /// @param price the expected ask price
    /// @param size the expected ask size
    /// @return this assertion for chaining
    public MarketDataSnapshotAssert hasAskAtPrice(final BigDecimal price, final BigDecimal size) {
        return hasEntryAtPrice('1', price, size);
    }

    /// Asserts that the book is empty (zero bid and zero ask levels).
    ///
    /// @return this assertion for chaining
    public MarketDataSnapshotAssert hasEmptyBook() {
        return hasBidLevels(0).hasAskLevels(0);
    }

    /// Asserts that the total number of levels matches the expected count.
    ///
    /// @param expected the expected total level count
    /// @return this assertion for chaining
    public MarketDataSnapshotAssert hasTotalLevels(final int expected) {
        isNotNull();
        try {
            int count = actual.getInt(NoMDEntries.FIELD);
            if (count != expected) {
                failWithMessage("Expected %d total levels but found %d", expected, count);
            }
        } catch (FieldNotFound e) {
            if (expected != 0) {
                failWithMessage("NoMDEntries (tag 268) not found in message");
            }
        }
        return this;
    }

    private int countEntriesByType(final char mdEntryType) {
        int count = 0;
        try {
            int numEntries = actual.getInt(NoMDEntries.FIELD);
            for (int i = 1; i <= numEntries; i++) {
                Group group = actual.getGroup(i, NoMDEntries.FIELD);
                if (group.getChar(MDEntryType.FIELD) == mdEntryType) {
                    count++;
                }
            }
        } catch (FieldNotFound ignored) {
            // No entries
        }
        return count;
    }

    private MarketDataSnapshotAssert hasEntryAtPrice(final char mdEntryType,
                                                      final BigDecimal price,
                                                      final BigDecimal size) {
        isNotNull();
        StringBuilder actualEntries = new StringBuilder();
        try {
            int numEntries = actual.getInt(NoMDEntries.FIELD);
            for (int i = 1; i <= numEntries; i++) {
                Group group = actual.getGroup(i, NoMDEntries.FIELD);
                char type = group.getChar(MDEntryType.FIELD);
                double px = group.getDouble(MDEntryPx.FIELD);
                double sz = group.getDouble(MDEntrySize.FIELD);
                if (actualEntries.length() > 0) {
                    actualEntries.append(", ");
                }
                actualEntries.append(type == '0' ? "bid" : type == '1' ? "ask" : Character.toString(type))
                        .append("@").append(px).append("x").append(sz);
                if (type == mdEntryType
                        && price.compareTo(BigDecimal.valueOf(px)) == 0
                        && size.compareTo(BigDecimal.valueOf(sz)) == 0) {
                    return this;
                }
            }
        } catch (FieldNotFound ignored) {
            // Fall through to failure
        }
        failWithMessage("Expected %s entry at price=%s size=%s but not found. Actual entries: [%s]",
            mdEntryType == '0' ? "bid" : "ask", price, size, actualEntries.toString());
        return this;
    }
}
