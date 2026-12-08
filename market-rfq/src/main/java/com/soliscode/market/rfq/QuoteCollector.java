/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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

    private final QuoteEntry[] entries;  // pre-allocated, one slot per dealer that quoted or passed
    private int count;
    private int tradeableCount;
    private @Nullable String lastRejectReason;

    // T-0301: per slot, the dealer and its flags. Dealers are found by a scan of at most
    // `maxDealers` slots: the ids the engine knows dealers by are not small session numbers (a
    // dealer id starts at 0x10000000), so they cannot index an array.
    private final int[] dealerSessionIds;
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
        this.passedDealers = new boolean[maxDealers];
        this.counteredDealers = new boolean[maxDealers];
        this.tradeableList = new ArrayList<>(maxDealers);
        this.allActiveList = new ArrayList<>(maxDealers);
    }

    /// The dealer's slot, or -1.
    private int slotOf(final int dealerSessionId) {
        for (int i = 0; i < count; i++) {
            if (dealerSessionIds[i] == dealerSessionId) {
                return i;
            }
        }
        return -1;
    }

    /// The dealer's slot, claimed if it has none; -1 when every slot is taken.
    private int claimSlot(final int dealerSessionId) {
        int slot = slotOf(dealerSessionId);
        if (slot >= 0 || count >= entries.length) {
            return slot;
        }
        dealerSessionIds[count] = dealerSessionId;
        passedDealers[count] = false;
        counteredDealers[count] = false;
        return count++;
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
        int existing = slotOf(dealerSessionId);
        // Q-S-4: check if dealer has PASSED
        if (existing >= 0 && passedDealers[existing]) {
            lastRejectReason = "Dealer has passed; cannot resubmit";
            return false;
        }
        if (existing >= 0 && entries[existing].isActive()) {
            // Q-S-2: existing active quote
            if (!allowUpdate) {
                lastRejectReason = "Duplicate quote; updates not allowed";
                return false;
            }
            // Replace existing
            QuoteEntry entry = entries[existing];
            if (entry.isTradeable()) {
                tradeableCount--;
            }
            entry.update(quoteId, bidPrice, askPrice, quantity, quoteType, validUntilTime);
            if (entry.isTradeable()) {
                tradeableCount++;
            }
            return true;
        }

        int slot = claimSlot(dealerSessionId);
        if (slot < 0) {
            lastRejectReason = "Maximum dealer capacity reached";
            return false;
        }
        QuoteEntry entry = entries[slot];
        entry.set(dealerSessionId, quoteId, bidPrice, askPrice, quantity, quoteType, validUntilTime);
        if (entry.isTradeable()) {
            tradeableCount++;
        }
        return true;
    }

    /// Marks the dealer as having passed and deactivates their quote.
    ///
    /// @param dealerSessionId the dealer's session identifier
    public void passByDealer(final int dealerSessionId) {
        int slot = claimSlot(dealerSessionId);
        if (slot < 0) {
            return;
        }
        passedDealers[slot] = true;
        if (entries[slot].isActive()) {
            if (entries[slot].isTradeable()) {
                tradeableCount--;
            }
            entries[slot].markPassed();
        }
    }

    /// Withdraws the dealer's active quote (e.g. on disconnect, or its QuoteCancel).
    ///
    /// @param dealerSessionId the dealer's session identifier
    /// @return `true` if the dealer had a live quote, now withdrawn
    public boolean withdrawByDealer(final int dealerSessionId) {
        int slot = slotOf(dealerSessionId);
        if (slot < 0 || !entries[slot].isActive()) {
            return false;
        }
        if (entries[slot].isTradeable()) {
            tradeableCount--;
        }
        entries[slot].markWithdrawn();
        return true;
    }

    /// T-0301: the dealer's live quote on this RFQ.
    ///
    /// @param dealerSessionId the dealer's session identifier
    /// @return its active quote, or `null`
    public @Nullable QuoteEntry liveQuoteOf(final int dealerSessionId) {
        int slot = slotOf(dealerSessionId);
        return slot >= 0 && entries[slot].isActive() ? entries[slot] : null;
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
        int slot = slotOf(dealerSessionId);
        return slot >= 0 && counteredDealers[slot];
    }

    /// Marks the dealer as having been countered.
    ///
    /// @param dealerSessionId the dealer's session identifier
    public void markCountered(final int dealerSessionId) {
        int slot = claimSlot(dealerSessionId);
        if (slot >= 0) {
            counteredDealers[slot] = true;
        }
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
            dealerSessionIds[i] = 0;
            passedDealers[i] = false;
            counteredDealers[i] = false;
            entries[i].reset();
        }
        count = 0;
        tradeableCount = 0;
        lastRejectReason = null;
    }

    /// ADR 066 (T-0614, section 4): writes the quotes, slot by slot, for the engine's snapshot.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        out.putInt(count);
        out.putInt(tradeableCount);
        for (int i = 0; i < count; i++) {
            out.putInt(dealerSessionIds[i]);
            out.putBoolean(passedDealers[i]);
            out.putBoolean(counteredDealers[i]);
            entries[i].write(out);
        }
    }

    /// ADR 066: reads what [#write] wrote, into a cleared collector.
    ///
    /// @param in the snapshot
    void read(final SnapshotIn in) {
        reset();
        int n = in.getInt();
        if (n > entries.length) {
            throw new IllegalStateException("RFQ snapshot: " + n + " quote slots, the processor has "
                + entries.length);
        }
        count = n;
        tradeableCount = in.getInt();
        for (int i = 0; i < n; i++) {
            dealerSessionIds[i] = in.getInt();
            passedDealers[i] = in.getBoolean();
            counteredDealers[i] = in.getBoolean();
            entries[i].read(in);
        }
    }

    /// Every slot; the state digest's.
    @Override
    public String toString() {
        StringBuilder out = new StringBuilder("quotes=").append(count).append('/').append(tradeableCount);
        for (int i = 0; i < count; i++) {
            out.append(" [").append(dealerSessionIds[i]).append(passedDealers[i] ? " passed" : "")
                .append(counteredDealers[i] ? " countered" : "").append(' ').append(entries[i]).append(']');
        }
        return out.toString();
    }
}
