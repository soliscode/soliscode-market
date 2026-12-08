/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqInstrumentTerms;

/// ADR 065 (T-0310, section 3): the facts an RFQ opens under, which the gateway resolves when it sends the
/// QuoteRequest and carries in its command-log entry, so that the RFQ engine reads no resolver and a replay
/// opens the RFQ as it was opened: each instrument's terms (instrument, then group, then venue), whether a
/// firm deals, a dealer's firm, and a requester firm's dealer relationships. The composition module
/// implements it from the reference data; the session layer depends on this interface only.
///
/// Thread safety: implementations are called on the order-entry library thread.
public interface RfqEntryTerms {

    /// No reference data: no terms (the engine's defaults), no dealer firms, no relationships.
    RfqEntryTerms NONE = new RfqEntryTerms() {
    };

    /// The terms of an instrument, as resolved now.
    ///
    /// @param instrumentId the instrument
    /// @return the terms, or `null` for the engine's defaults
    default @Nullable RfqInstrumentTerms terms(final int instrumentId) {
        return null;
    }

    /// Whether a firm is a dealer firm: it has a session that may quote.
    ///
    /// @param firmId the firm
    /// @return `true` when it deals
    default boolean isDealerFirm(final int firmId) {
        return false;
    }

    /// The firm of a session's CompID (a listed dealer's).
    ///
    /// @param compId the CompID
    /// @return the firm, 0 for none or unknown
    default int firmOf(final String compId) {
        return 0;
    }

    /// The requester firm's dealer relationships: the dealer firms its sessions may ask.
    ///
    /// @param requesterFirmId the requester's firm, 0 for none
    /// @return the dealer firms it may ask (sorted, possibly empty), or `null` when it may ask every one
    default int @Nullable [] allowedDealerFirms(final int requesterFirmId) {
        return null;
    }

    /// Puts the facts a QuoteRequest opens under in its command: the terms of its instrument (a list's: each
    /// line's), the facts of each dealer firm it (or a line) names and of each firm of a dealer its
    /// instruments' lists hold, and the requester's relationship policy.
    ///
    /// @param terms the resolver
    /// @param cmd the QuoteRequest's command, its instrument, lines and named dealers set
    /// @param requesterFirmId the requester's firm, 0 for none
    static void apply(final RfqEntryTerms terms, final MutableRfqCommand cmd, final int requesterFirmId) {
        Set<Integer> firms = new LinkedHashSet<>();
        if (cmd.lineCount() == 0) {
            RfqInstrumentTerms t = terms.terms(cmd.instrumentId());
            cmd.instrumentTerms(t);
            for (int i = 0; i < cmd.namedDealerCount(); i++) {
                firms.add(cmd.namedDealer(i));
            }
            listedFirms(terms, t, firms);
        } else {
            for (int line = 0; line < cmd.lineCount(); line++) {
                RfqInstrumentTerms t = terms.terms(cmd.lineInstrumentId(line));
                cmd.lineInstrumentTerms(line, t);
                for (int i = 0; i < cmd.lineNamedDealerCount(line); i++) {
                    firms.add(cmd.lineNamedDealer(line, i));
                }
                listedFirms(terms, t, firms);
            }
        }
        int[] allowed = terms.allowedDealerFirms(requesterFirmId);
        int[] ids = new int[firms.size()];
        boolean[] deals = new boolean[ids.length];
        boolean[] mayBeAsked = new boolean[ids.length];
        int i = 0;
        for (final int firm : firms) {
            ids[i] = firm;
            deals[i] = terms.isDealerFirm(firm);
            mayBeAsked[i] = allowed == null || (firm > 0 && Arrays.binarySearch(allowed, firm) >= 0);
            i++;
        }
        cmd.dealerFirms(ids, deals, mayBeAsked);
        cmd.relationships(allowed != null, allowed != null ? allowed.clone() : new int[0]);
    }

    /// The firms of the dealers an instrument's list holds.
    private static void listedFirms(final RfqEntryTerms terms, final @Nullable RfqInstrumentTerms t,
                                    final Set<Integer> firms) {
        if (t == null || t.dealerListKind() != RfqInstrumentTerms.LISTED) {
            return;
        }
        for (final String compId : t.dealerCompIds()) {
            int firm = terms.firmOf(compId);
            if (firm > 0) {
                firms.add(firm);
            }
        }
    }
}
