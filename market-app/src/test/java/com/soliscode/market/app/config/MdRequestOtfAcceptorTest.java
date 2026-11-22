/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.marketdata.fixmd.MdRequestedEntryTypes;

import uk.co.real_logic.artio.util.MutableAsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0423 — the fields [MdArtioSessionHandler.MdRequestOtfAcceptor] reads from a `35=V` or
/// `35=BW`, one at a time.
@Tag("unit")
final class MdRequestOtfAcceptorTest {

    private final MdArtioSessionHandler.MdRequestOtfAcceptor acceptor =
            new MdArtioSessionHandler.MdRequestOtfAcceptor();

    @Test
    @DisplayName("the identifier fields are copied and truncated to their buffers")
    void theIdentifierFieldsAreCopiedAndTruncatedToTheirBuffers() {
        field(262, "REQ-1");
        field(1128, "9");
        field(1346, "APP-1");
        field(1355, "AAPL");
        field(55, "X".repeat(100));

        assertThat(text(acceptor.mdReqIdBuffer(), acceptor.mdReqIdLength())).isEqualTo("REQ-1");
        assertThat(text(acceptor.applVerIdBuffer(), acceptor.applVerIdLength())).isEqualTo("9");
        assertThat(text(acceptor.applReqIdBuffer(), acceptor.applReqIdLength())).isEqualTo("APP-1");
        assertThat(text(acceptor.refApplIdBuffer(), acceptor.refApplIdLength())).isEqualTo("AAPL");
        assertThat(acceptor.symbolLength()).isEqualTo(acceptor.symbolBuffer().length);
        assertThat(acceptor.symbols()).containsExactly("X".repeat(acceptor.symbolBuffer().length));
    }

    @Test
    @DisplayName("the value fields are read and empty ones leave the defaults")
    void theValueFieldsAreReadAndEmptyOnesLeaveTheDefaults() {
        field(263, "");
        field(265, "");
        field(146, "");
        field(1182, "");
        field(1183, "");
        assertThat(acceptor.subscriptionRequestType()).isZero();
        assertThat(acceptor.isIncremental()).isFalse();
        assertThat(acceptor.noRelatedSym()).isZero();
        assertThat(acceptor.hasReplayRange()).isFalse();

        field(263, "2");
        field(265, "0");
        assertThat(acceptor.isIncremental()).as("MDUpdateType 0 is a full refresh").isFalse();
        field(265, "1");
        field(146, "12x");
        field(1182, "5");
        field(1183, "9z");

        assertThat(acceptor.subscriptionRequestType()).isEqualTo((byte) '2');
        assertThat(acceptor.isIncremental()).isTrue();
        assertThat(acceptor.noRelatedSym()).as("digits up to the first other character").isEqualTo(12);
        assertThat(acceptor.applBegSeqNo()).isEqualTo(5L);
        assertThat(acceptor.applEndSeqNo()).isEqualTo(9L);
        assertThat(acceptor.hasReplayRange()).isTrue();
    }

    @Test
    @DisplayName("an entry type of more than one character is unsupported")
    void anEntryTypeOfMoreThanOneCharacterIsUnsupported() {
        field(269, "2");
        assertThat(acceptor.entryTypes()).isEqualTo(MdRequestedEntryTypes.TRADE);

        field(269, "10");
        assertThat(acceptor.entryTypes()).isEqualTo(MdRequestedEntryTypes.TRADE | MdRequestedEntryTypes.UNSUPPORTED);
    }

    @Test
    @DisplayName("a tag the request is not read for changes nothing and reset clears every field")
    void aTagTheRequestIsNotReadForChangesNothingAndResetClearsEveryField() {
        field(58, "text");
        assertThat(acceptor.mdReqIdLength()).isZero();
        assertThat(acceptor.symbolCount()).isZero();

        field(262, "REQ-1");
        field(55, "AAPL");
        field(265, "1");
        acceptor.reset();

        assertThat(acceptor.mdReqIdLength()).isZero();
        assertThat(acceptor.symbolCount()).isZero();
        assertThat(acceptor.isIncremental()).isFalse();
    }

    private void field(final int tag, final String value) {
        final byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        final MutableAsciiBuffer buffer = new MutableAsciiBuffer(new byte[Math.max(1, bytes.length) + 4]);
        buffer.putBytes(2, bytes);
        acceptor.onField(tag, buffer, 2, bytes.length);
    }

    private static String text(final byte[] bytes, final int length) {
        return new String(bytes, 0, length, StandardCharsets.US_ASCII);
    }
}
