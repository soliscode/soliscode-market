/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 065 (T-0310, section 3): the facts a QuoteRequest opens under, put in its entry ([RfqEntryTerms#apply]):
/// the instruments' terms, the dealer firms named or listed, and the requester's relationship policy.
@Tag("unit")
class RfqEntryTermsTest {

    private static final int REQ_FIRM = 1;
    private static final int DEALER_FIRM = 2;
    private static final int OTHER_FIRM = 3;
    private static final int LISTED_FIRM = 4;

    /// Instrument 1 lists dealer DLR4 (firm 4); instrument 2 asks every dealer.
    private static RfqInstrumentTerms terms(final int instrumentId) {
        boolean listed = instrumentId == 1;
        return new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS, RfqDealerFeedback.TRADED_AWAY, true, 0L,
                RfqQuoteLife.PAST_CLOSE, 5, 1, 1, false, false, RfqWindowType.TIMER, 30_000L, 1,
                listed ? RfqInstrumentTerms.LISTED : RfqInstrumentTerms.EVERY_DEALER,
                listed ? List.of("DLR4", "UNKNOWN") : List.of());
    }

    private static RfqEntryTerms resolver(final int @Nullable [] allowed) {
        return new RfqEntryTerms() {
            @Override
            public RfqInstrumentTerms terms(final int instrumentId) {
                return RfqEntryTermsTest.terms(instrumentId);
            }

            @Override
            public boolean isDealerFirm(final int firmId) {
                return firmId == DEALER_FIRM || firmId == LISTED_FIRM;
            }

            @Override
            public int firmOf(final String compId) {
                return Map.of("DLR4", LISTED_FIRM).getOrDefault(compId, 0);
            }

            @Override
            public int @Nullable [] allowedDealerFirms(final int requesterFirmId) {
                return allowed;
            }
        };
    }

    private static MutableRfqCommand single(final int instrumentId, final int... named) {
        return new MutableRfqCommand().commandType(1).instrumentId(instrumentId).namedDealers(named);
    }

    @Test
    @DisplayName("an unrestricted requester may ask every firm it names; the terms are the instrument's")
    void anUnrestrictedRequester() {
        MutableRfqCommand cmd = single(2, DEALER_FIRM, OTHER_FIRM);
        RfqEntryTerms.apply(resolver(null), cmd, REQ_FIRM);

        assertThat(cmd.instrumentTerms()).isEqualTo(terms(2));
        assertThat(cmd.relationshipsRestricted()).isFalse();
        assertThat(cmd.allowedDealerFirmCount()).isZero();
        assertThat(cmd.dealerFirmCount()).isEqualTo(2);
        assertThat(cmd.dealerFirmId(0)).isEqualTo(DEALER_FIRM);
        assertThat(cmd.dealerFirmDeals(0)).isTrue();
        assertThat(cmd.dealerFirmMayBeAsked(0)).isTrue();
        assertThat(cmd.dealerFirmId(1)).isEqualTo(OTHER_FIRM);
        assertThat(cmd.dealerFirmDeals(1)).as("not a dealer firm").isFalse();
        assertThat(cmd.dealerFirmMayBeAsked(1)).isTrue();
    }

    @Test
    @DisplayName("a restricted requester carries its allowed firms; a named firm outside them may not be asked")
    void aRestrictedRequester() {
        MutableRfqCommand cmd = single(1, DEALER_FIRM, OTHER_FIRM);
        RfqEntryTerms.apply(resolver(new int[] {DEALER_FIRM, LISTED_FIRM}), cmd, REQ_FIRM);

        assertThat(cmd.relationshipsRestricted()).isTrue();
        assertThat(cmd.allowedDealerFirmCount()).isEqualTo(2);
        assertThat(cmd.allowedDealerFirm(0)).isEqualTo(DEALER_FIRM);
        assertThat(cmd.allowedDealerFirm(1)).isEqualTo(LISTED_FIRM);
        assertThat(cmd.dealerFirmCount()).as("the named firms and the listed dealer's firm").isEqualTo(3);
        assertThat(cmd.dealerFirmMayBeAsked(0)).isTrue();
        assertThat(cmd.dealerFirmMayBeAsked(1)).isFalse();
        assertThat(cmd.dealerFirmId(2)).isEqualTo(LISTED_FIRM);
        assertThat(cmd.dealerFirmDeals(2)).isTrue();
        assertThat(cmd.dealerFirmMayBeAsked(2)).isTrue();
    }

    @Test
    @DisplayName("a requester whose relationships allow no firm carries an empty set, and may ask none")
    void aRequesterAllowedNoFirm() {
        MutableRfqCommand cmd = single(2, DEALER_FIRM);
        RfqEntryTerms.apply(resolver(new int[0]), cmd, REQ_FIRM);

        assertThat(cmd.relationshipsRestricted()).isTrue();
        assertThat(cmd.allowedDealerFirmCount()).isZero();
        assertThat(cmd.dealerFirmMayBeAsked(0)).isFalse();
    }

    @Test
    @DisplayName("each line of a list carries its own terms, and the firms of every line are given once")
    void eachLineCarriesItsOwnTerms() {
        MutableRfqCommand cmd = new MutableRfqCommand().commandType(1)
                .addLine(0L, 1, 0, 10L, 0L, 1, 0, new int[] {DEALER_FIRM})
                .addLine(0L, 2, 1, 20L, 0L, 1, 0, new int[] {DEALER_FIRM, OTHER_FIRM});
        RfqEntryTerms.apply(resolver(null), cmd, REQ_FIRM);

        assertThat(cmd.instrumentTerms()).as("a list's terms are its lines'").isNull();
        assertThat(cmd.lineInstrumentTerms(0)).isEqualTo(terms(1));
        assertThat(cmd.lineInstrumentTerms(1)).isEqualTo(terms(2));
        assertThat(cmd.dealerFirmCount()).isEqualTo(3);
        assertThat(cmd.dealerFirmId(0)).isEqualTo(DEALER_FIRM);
        assertThat(cmd.dealerFirmId(1)).isEqualTo(LISTED_FIRM);
        assertThat(cmd.dealerFirmId(2)).isEqualTo(OTHER_FIRM);
    }

    @Test
    @DisplayName("without reference data the entry carries no terms, no firms and no relationships")
    void withoutReferenceData() {
        MutableRfqCommand cmd = single(1, DEALER_FIRM);
        RfqEntryTerms.apply(RfqEntryTerms.NONE, cmd, REQ_FIRM);
        assertThat(cmd.instrumentTerms()).isNull();
        assertThat(cmd.dealerFirmCount()).isEqualTo(1);
        assertThat(cmd.dealerFirmDeals(0)).isFalse();
        assertThat(cmd.dealerFirmMayBeAsked(0)).isTrue();
        assertThat(cmd.relationshipsRestricted()).isFalse();
        assertThat(RfqEntryTerms.NONE.firmOf("X")).isZero();
        assertThat(RfqEntryTerms.NONE.terms(1)).isNull();
    }
}
