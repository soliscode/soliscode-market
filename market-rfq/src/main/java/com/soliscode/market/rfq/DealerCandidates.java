/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.function.IntPredicate;

import com.soliscode.market.api.RfqCommand;

/// T-0311 (RQ-11, Feature 011 design "Dealer selection"): whom an RFQ invites, from the dealers it may ask:
/// the candidates in the list's order, then one dealer of each firm, the firms in an order rotated by the RFQ
/// id when more are eligible than fit, then the firms' further dealers. One per processor; its scratch is
/// sized at the processor's capacity and grown only when a longer dealer list is first seen: the candidates
/// and their firm keys (the firm id, or minus the dealer id for one with no firm), and the distinct firm
/// keys in order.
///
/// Thread safety: the RFQ consumer thread only.
final class DealerCandidates {

    private int[] candidates;
    private int[] candidateKeys;
    private boolean[] candidateTaken;
    private int[] firmKeys;
    private int count;

    /// Creates the scratch.
    ///
    /// @param maxDealers the processor's dealer slots
    DealerCandidates(final int maxDealers) {
        this.candidates = new int[maxDealers];
        this.candidateKeys = new int[maxDealers];
        this.candidateTaken = new boolean[maxDealers];
        this.firmKeys = new int[maxDealers];
    }

    /// The dealers that may be invited, in the list's order: logged on, not the requester nor its own
    /// firm's, of a named firm when the request names any, else allowed by the requester's relationships.
    ///
    /// @param command the request
    /// @param dealers the instrument's dealers, or every dealer logged on
    /// @param requester the requester, never invited to its own RFQ
    /// @param requesterDealer the requester's own dealer id, or 0
    /// @param requesterFirm the requester's firm
    /// @param online whether a dealer is logged on
    /// @param policy the firms behind the dealers and the relationships
    void collect(final RfqCommand command, final int[] dealers, final int requester, final int requesterDealer,
                 final int requesterFirm, final IntPredicate online, final DealerPolicy policy) {
        if (candidates.length < dealers.length) {
            candidates = new int[dealers.length];
            candidateKeys = new int[dealers.length];
            candidateTaken = new boolean[dealers.length];
            firmKeys = new int[dealers.length];
        }
        int named = command.namedDealerCount();
        count = 0;
        for (final int dealer : dealers) {
            if (dealer == requester || (requesterDealer != 0 && dealer == requesterDealer) || !online.test(dealer)) {
                continue;
            }
            int firm = policy.firmOf(dealer);
            if (firm != DealerPolicy.NO_FIRM && firm == requesterFirm) {
                continue;
            }
            if (named > 0 ? !DealerChoice.isNamed(command, firm) : !policy.mayAsk(requesterFirm, firm)) {
                continue;
            }
            candidates[count] = dealer;
            candidateKeys[count] = firm != DealerPolicy.NO_FIRM ? firm : -dealer;
            candidateTaken[count] = false;
            count++;
        }
    }

    /// Invites the candidates [#collect] found, up to `capacity`, into `invited` (each dealer's done and
    /// passed flags cleared): one dealer of each firm, the firms rotated by `rfqId` when more are eligible
    /// than fit (so each RFQ starts with a different one, T-0304), then the firms' further dealers.
    ///
    /// @param rfqId the RFQ
    /// @param capacity the most dealers invited
    /// @param invited the invited dealers, filled from 0
    /// @param done each invited dealer's done flag
    /// @param passed each invited dealer's passed flag
    /// @return the number of dealers invited times 65,536 plus the number of distinct firms invited
    long invite(final long rfqId, final int capacity, final int[] invited, final boolean[] done,
                final boolean[] passed) {
        int firmCount = distinctFirms();
        if (firmCount == 0) {
            return 0L;
        }
        int start = count > capacity ? (int) Math.floorMod(rfqId, (long) firmCount) : 0;
        int invitedCount = 0;
        int invitedFirms = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int k = 0; k < firmCount && invitedCount < capacity; k++) {
                int key = firmKeys[(start + k) % firmCount];
                for (int i = 0; i < count && invitedCount < capacity; i++) {
                    if (candidateKeys[i] != key || candidateTaken[i]) {
                        continue;
                    }
                    candidateTaken[i] = true;
                    done[invitedCount] = false;
                    passed[invitedCount] = false;
                    invited[invitedCount++] = candidates[i];
                    if (pass == 0) {
                        invitedFirms++;
                        break;
                    }
                }
            }
        }
        return ((long) invitedCount << 16) | invitedFirms;
    }

    /// Fills [#firmKeys] with the candidates' distinct firm keys in order; returns how many.
    private int distinctFirms() {
        int firmCount = 0;
        for (int i = 0; i < count; i++) {
            int key = candidateKeys[i];
            boolean seen = false;
            for (int f = 0; f < firmCount; f++) {
                if (firmKeys[f] == key) {
                    seen = true;
                    break;
                }
            }
            if (!seen) {
                firmKeys[firmCount++] = key;
            }
        }
        return firmCount;
    }
}
