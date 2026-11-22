/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0311 (RQ-11): the Parties entries of a QuoteRequest read field by field, as the parser without
/// a dictionary gives them: in orders the encoder never writes, too.
@Tag("unit")
class QuoteRequestPartiesReaderTest {

    private final ArtioFixDecoders.PartiesReader reader = new ArtioFixDecoders.PartiesReader();

    private void field(final int tag, final String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        MutableAsciiBuffer buffer = new MutableAsciiBuffer(bytes);
        reader.onField(tag, buffer, 0, bytes.length);
    }

    @Test
    @DisplayName("a party id source before any party id is refused")
    void aPartyIdSourceBeforeAnyPartyIdIsRefused() {
        field(ArtioFixDecoders.TAG_PARTY_ID_SOURCE, "D");
        field(ArtioFixDecoders.TAG_PARTY_ID, "2");
        field(ArtioFixDecoders.TAG_PARTY_ROLE, "35");
        reader.end();

        assertThat(reader.problem()).isEqualTo("PartyID (448) must begin each Parties entry");
    }

    @Test
    @DisplayName("a party role before any party id is refused")
    void aPartyRoleBeforeAnyPartyIdIsRefused() {
        field(ArtioFixDecoders.TAG_PARTY_ROLE, "35");
        reader.end();

        assertThat(reader.problem()).isEqualTo("PartyID (448) must begin each Parties entry");
    }

    @Test
    @DisplayName("leading zeros name the same firm once and in order")
    void leadingZerosNameTheSameFirmOnceAndInOrder() {
        field(ArtioFixDecoders.TAG_PARTY_ID, "0005");
        field(ArtioFixDecoders.TAG_PARTY_ID_SOURCE, "D");
        field(ArtioFixDecoders.TAG_PARTY_ROLE, "35");
        field(ArtioFixDecoders.TAG_PARTY_ID, "5");
        field(ArtioFixDecoders.TAG_PARTY_ID_SOURCE, "D");
        field(ArtioFixDecoders.TAG_PARTY_ROLE, "35");
        field(ArtioFixDecoders.TAG_PARTY_ID, "3");
        field(ArtioFixDecoders.TAG_PARTY_ID_SOURCE, "D");
        field(ArtioFixDecoders.TAG_PARTY_ROLE, "35");
        reader.end();

        assertThat(reader.problem()).isNull();
        assertThat(reader.distinctNamed()).isEqualTo(2);
        assertThat(reader.named()).containsExactly(5, 3);
    }

    @Test
    @DisplayName("firm zero is no firm and is refused")
    void firmZeroIsNoFirmAndIsRefused() {
        field(ArtioFixDecoders.TAG_PARTY_ID, "0");
        field(ArtioFixDecoders.TAG_PARTY_ID_SOURCE, "D");
        field(ArtioFixDecoders.TAG_PARTY_ROLE, "35");
        reader.end();

        assertThat(reader.problem()).isEqualTo("PartyID (448) of a named dealer must be a firm id: 0");
    }

    @Test
    @DisplayName("another role is ignored whatever its source")
    void anotherRoleIsIgnoredWhateverItsSource() {
        field(ArtioFixDecoders.TAG_PARTY_ID, "TRADER-1");
        field(ArtioFixDecoders.TAG_PARTY_ID_SOURCE, "C");
        field(ArtioFixDecoders.TAG_PARTY_ROLE, "11");
        reader.end();

        assertThat(reader.problem()).isNull();
        assertThat(reader.distinctNamed()).isZero();
    }

    @Test
    @DisplayName("reset forgets the last message")
    void resetForgetsTheLastMessage() {
        field(ArtioFixDecoders.TAG_PARTY_ROLE, "35");
        reader.reset();
        reader.end();

        assertThat(reader.problem()).isNull();
        assertThat(reader.distinctNamed()).isZero();
    }
}
