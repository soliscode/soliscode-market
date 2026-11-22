/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import uk.co.real_logic.artio.fields.DecimalFloat;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0425: a QuoteRequest line's fields read twice ([ArtioFixDecoders.RequestLine]), and the Parties
/// entries' PartyRole (452) read as a number ([ArtioFixDecoders.PartiesReader]).
@Tag("unit")
class ArtioFixDecodersLineTest {

    private final DecimalFloat decimal = new DecimalFloat();

    private void field(final ArtioFixDecoders.RequestLine line, final int tag, final String value) {
        MutableAsciiBuffer b = new MutableAsciiBuffer(value.getBytes(StandardCharsets.US_ASCII));
        line.onField(tag, b, 0, value.length(), decimal);
    }

    private static void field(final ArtioFixDecoders.PartiesReader parties, final int tag, final String value) {
        MutableAsciiBuffer b = new MutableAsciiBuffer(value.getBytes(StandardCharsets.US_ASCII));
        parties.onField(tag, b, 0, value.length());
    }

    @ParameterizedTest
    @ValueSource(ints = {ArtioFixDecoders.TAG_SYMBOL, ArtioFixDecoders.TAG_SECURITY_ID,
        ArtioFixDecoders.TAG_SECURITY_ID_SOURCE, ArtioFixDecoders.TAG_SIDE, ArtioFixDecoders.TAG_ORDER_QTY,
        ArtioFixDecoders.TAG_EXPIRE_TIME, ArtioFixDecoders.TAG_QUOTE_TYPE, ArtioFixDecoders.TAG_ACCOUNT})
    @DisplayName("a line field sent twice marks the line repeated")
    void aLineFieldSentTwiceMarksTheLineRepeated(final int tag) {
        ArtioFixDecoders.RequestLine line = new ArtioFixDecoders.RequestLine();
        field(line, tag, "1");
        assertThat(line.repeated).as("once").isFalse();
        field(line, tag, "1");
        assertThat(line.repeated).as("twice").isTrue();
    }

    @Test
    @DisplayName("Parties fields repeat by entry and never mark the line repeated")
    void partiesFieldsNeverMarkTheLineRepeated() {
        ArtioFixDecoders.RequestLine line = new ArtioFixDecoders.RequestLine();
        for (int i = 0; i < 2; i++) {
            field(line, ArtioFixDecoders.TAG_PARTY_ID, "7");
            field(line, ArtioFixDecoders.TAG_PARTY_ID_SOURCE, "D");
            field(line, ArtioFixDecoders.TAG_PARTY_ROLE, "35");
        }
        assertThat(line.repeated).isFalse();
        line.parties.end();
        assertThat(line.parties.distinctNamed()).as("the same firm twice").isEqualTo(1);
    }

    @Test
    @DisplayName("an empty PartyRole is no role and the entry is refused")
    void anEmptyPartyRoleIsNoRole() {
        ArtioFixDecoders.PartiesReader parties = new ArtioFixDecoders.PartiesReader();
        field(parties, ArtioFixDecoders.TAG_PARTY_ID, "7");
        field(parties, ArtioFixDecoders.TAG_PARTY_ROLE, "");
        parties.end();
        assertThat(parties.problem()).isEqualTo("PartyRole (452) is required on each Parties entry");
    }

    @ParameterizedTest
    @ValueSource(strings = {"3X", "1234567890"})
    @DisplayName("a PartyRole that is not a small number names no dealer")
    void aPartyRoleThatIsNotASmallNumberNamesNoDealer(final String role) {
        ArtioFixDecoders.PartiesReader parties = new ArtioFixDecoders.PartiesReader();
        field(parties, ArtioFixDecoders.TAG_PARTY_ID, "7");
        field(parties, ArtioFixDecoders.TAG_PARTY_ID_SOURCE, "D");
        field(parties, ArtioFixDecoders.TAG_PARTY_ROLE, role);
        parties.end();
        assertThat(parties.problem()).isNull();
        assertThat(parties.distinctNamed()).isZero();
    }
}
