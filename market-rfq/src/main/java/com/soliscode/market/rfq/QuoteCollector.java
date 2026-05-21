package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Quote;

/// Per-RFQ quote set. Maintains per-dealer state and enforces Q-S-1..Q-S-6.
///
/// Uses pre-allocated arrays sized to `maxDealers`. No heap allocation
/// after construction. Reset between RFQ sessions.
///
/// Thread safety: NOT thread-safe. Single-threaded access from RfqProcessor.
public class QuoteCollector {

    private final QuoteEntry[] entries;  // pre-allocated
    private int count;
    private int tradeableCount;
    private @Nullable String lastRejectReason;

    // Parallel arrays for O(1) dealer lookup
    private final int[] dealerSessionIds;
    private final int[] dealerToIndex;   // sparse index by dealerSessionId (1-based; 0 = not present)
    private final boolean[] passedDealers;
    private final boolean[] counteredDealers;

    /// Reusable lists for collection (to avoid allocation during rank calls)
    private final List<Quote> tradeableList;
    private final List<Quote> allActiveList;

    /// Creates a collector pre-allocated for the given dealer capacity.
    ///
    /// @param maxDealers maximum number of concurrent dealers
    public QuoteCollector(final int maxDealers) {
        this.entries = new QuoteEntry[maxDealers];
        for (int i = 0; i < maxDealers; i++) {
            entries[i] = new QuoteEntry();
        }
        this.dealerSessionIds = new int[maxDealers];
        this.dealerToIndex = new int[65536]; // sparse by sessionId
        this.passedDealers = new boolean[65536];
        this.counteredDealers = new boolean[65536];
        this.tradeableList = new ArrayList<>(maxDealers);
        this.allActiveList = new ArrayList<>(maxDealers);
    }

    /// Adds or replaces a quote from a dealer.
    ///
    /// @param dealerSessionId the dealer's session identifier
    /// @param quoteId the quote identifier
    /// @param bidPrice bid price (fixed-point)
    /// @param askPrice ask price (fixed-point)
    /// @param quantity quoted quantity
    /// @param quoteType 0 for indicative, 1 for tradeable
    /// @param validUntilTime expiry epoch ms (0 = no expiry)
    /// @param allowUpdate whether to allow replacement of existing quotes
    /// @return `true` if accepted, `false` if rejected (reason in `lastRejectReason()`)
    public boolean addOrReplace(final int dealerSessionId, final long quoteId,
                                final long bidPrice, final long askPrice, final long quantity,
                                final int quoteType, final long validUntilTime,
                                final boolean allowUpdate) {
        // Q-S-4: check if dealer has PASSED
        if (passedDealers[dealerSessionId]) {
            lastRejectReason = "Dealer has passed; cannot resubmit";
            return false;
        }

        int existingIdx = dealerToIndex[dealerSessionId];
        if (existingIdx > 0 && entries[existingIdx - 1].isActive()) {
            // Q-S-2: existing active quote
            if (!allowUpdate) {
                lastRejectReason = "Duplicate quote; updates not allowed";
                return false;
            }
            // Replace existing
            QuoteEntry existing = entries[existingIdx - 1];
            if (existing.isTradeable()) {
                tradeableCount--;
            }
            existing.update(quoteId, bidPrice, askPrice, quantity,
                           quoteType, validUntilTime);
            if (existing.isTradeable()) {
                tradeableCount++;
            }
            return true;
        }

        // New quote from this dealer
        if (count >= entries.length) {
            lastRejectReason = "Maximum dealer capacity reached";
            return false;
        }

        QuoteEntry entry = entries[count];
        entry.set(dealerSessionId, quoteId, bidPrice, askPrice, quantity,
                  quoteType, validUntilTime);
        dealerSessionIds[count] = dealerSessionId;
        dealerToIndex[dealerSessionId] = count + 1; // 1-based
        count++;
        if (entry.isTradeable()) {
            tradeableCount++;
        }
        return true;
    }

    /// Marks the dealer as having passed and deactivates their quote.
    ///
    /// @param dealerSessionId the dealer's session identifier
    public void passByDealer(final int dealerSessionId) {
        passedDealers[dealerSessionId] = true;
        int idx = dealerToIndex[dealerSessionId];
        if (idx > 0 && entries[idx - 1].isActive()) {
            if (entries[idx - 1].isTradeable()) {
                tradeableCount--;
            }
            entries[idx - 1].markPassed();
        }
    }

    /// Withdraws the dealer's active quote (e.g. on disconnect).
    ///
    /// @param dealerSessionId the dealer's session identifier
    public void withdrawByDealer(final int dealerSessionId) {
        int idx = dealerToIndex[dealerSessionId];
        if (idx > 0 && entries[idx - 1].isActive()) {
            if (entries[idx - 1].isTradeable()) {
                tradeableCount--;
            }
            entries[idx - 1].markWithdrawn();
        }
    }

    /// Marks the quote as expired by quote ID.
    ///
    /// @param quoteId the quote identifier
    public void expireQuote(final long quoteId) {
        QuoteEntry entry = getByQuoteId(quoteId);
        if (entry != null && entry.isActive()) {
            if (entry.isTradeable()) {
                tradeableCount--;
            }
            entry.markExpired();
        }
    }

    /// Finds a quote entry by quote ID.
    ///
    /// @param quoteId the quote identifier
    /// @return the matching entry, or `null` if not found
    public @Nullable QuoteEntry getByQuoteId(final long quoteId) {
        for (int i = 0; i < count; i++) {
            if (entries[i].quoteId() == quoteId) {
                return entries[i];
            }
        }
        return null;
    }

    /// Returns the number of currently tradeable quotes.
    ///
    /// @return tradeable quote count
    public int tradeableQuoteCount() { return tradeableCount; }

    /// Returns the reason the last `addOrReplace` was rejected, or `null`.
    ///
    /// @return rejection reason, or `null` if the last call succeeded
    public @Nullable String lastRejectReason() { return lastRejectReason; }

    /// Returns whether this dealer has been countered in this session.
    ///
    /// @param dealerSessionId the dealer's session identifier
    /// @return `true` if countered
    public boolean wasCountered(final int dealerSessionId) {
        return counteredDealers[dealerSessionId];
    }

    /// Marks the dealer as having been countered.
    ///
    /// @param dealerSessionId the dealer's session identifier
    public void markCountered(final int dealerSessionId) {
        counteredDealers[dealerSessionId] = true;
    }

    /// Iterates over all dealers with active quotes, invoking the callback for each.
    ///
    /// @param callback consumer invoked with each active dealer's session ID
    public void forEachActiveDealer(final IntConsumer callback) {
        for (int i = 0; i < count; i++) {
            if (entries[i].isActive()) {
                callback.accept(entries[i].dealerSessionId());
            }
        }
    }

    /// Returns all active tradeable quotes as a list for ranking.
    /// The returned list is pre-allocated and reused.
    ///
    /// @return mutable list of tradeable quotes (reused across calls)
    public List<Quote> collectTradeableQuotes() {
        tradeableList.clear();
        for (int i = 0; i < count; i++) {
            if (entries[i].isTradeable()) {
                tradeableList.add(entries[i]);
            }
        }
        return tradeableList;
    }

    /// Returns all active quotes (tradeable + indicative) for presentation.
    ///
    /// @return mutable list of all active quotes (reused across calls)
    public List<Quote> collectAllActiveQuotes() {
        allActiveList.clear();
        for (int i = 0; i < count; i++) {
            if (entries[i].isActive()) {
                allActiveList.add(entries[i]);
            }
        }
        return allActiveList;
    }

    /// Resets all state for reuse in a new RFQ session.
    public void reset() {
        for (int i = 0; i < count; i++) {
            int sid = dealerSessionIds[i];
            dealerToIndex[sid] = 0;
            passedDealers[sid] = false;
            counteredDealers[sid] = false;
            entries[i].reset();
        }
        count = 0;
        tradeableCount = 0;
        lastRejectReason = null;
    }
}
