/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0355 (RQ-21): the repeating groups read from the venue's `FIX44.xml`, which keep each line of an
/// RFQ list together when Artio's parser reads it.
@Tag("unit")
class FixGroupFieldsTest {

    @Test
    @DisplayName("a quote requests no related sym holds every field of its entries and its nested groups")
    void aQuoteRequestsNoRelatedSymHoldsEveryFieldOfItsEntriesAndItsNestedGroups() {
        Map<Integer, Set<Integer>> groups = FixGroupFields.groups("QuoteRequest");
        // The Instrument component (Symbol, SecurityID, SecurityIDSource, NoSecurityAltID, NoEvents,
        // MaturityDate), the line's own fields (QuoteType, Side, OrderQty, Account, ExpireTime,
        // TransactTime), Stipulations, the legs, the quote qualifiers and Parties.
        assertThat(groups.get(146)).contains(55, 48, 22, 454, 864, 541, 537, 54, 38, 1, 126, 60, 232, 555, 735,
                453, 423, 44);
        assertThat(groups.get(453)).as("Parties").contains(448, 447, 452, 802);
        assertThat(groups.get(802)).as("PartySubIDs").contains(523, 803);
        assertThat(groups.get(454)).as("SecurityAltIDs").contains(455, 456);
        assertThat(groups.get(146)).as("top-level fields end the group").doesNotContain(131, 58);
    }

    @Test
    @DisplayName("a quote request rejects no related sym holds the instrument")
    void aQuoteRequestRejectsNoRelatedSymHoldsTheInstrument() {
        assertThat(FixGroupFields.groups("QuoteRequestReject").get(146)).contains(55, 48, 22, 54, 38);
    }

    @Test
    @DisplayName("the dictionary maps each groups tag to its fields")
    void theDictionaryMapsEachGroupsTagToItsFields() {
        var dictionary = FixGroupFields.of("QuoteRequest");
        assertThat(dictionary.contains(146, 55)).isTrue();
        assertThat(dictionary.contains(146, 453)).as("Parties nested in the line").isTrue();
        assertThat(dictionary.contains(453, 448)).isTrue();
        assertThat(dictionary.contains(146, 131)).isFalse();
    }

    @Test
    @DisplayName("a message the dictionary has not is refused")
    void aMessageTheDictionaryHasNotIsRefused() {
        assertThatThrownBy(() -> FixGroupFields.groups("NoSuchMessage"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("NoSuchMessage");
    }
}
