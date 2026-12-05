/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0584 (ADR 058, section 4) — a gateway's reading of publication messages: headers, the sequence,
/// gaps and lost parts.
@Tag("unit")
class PublicationAssemblerTest {

    private static final long START = 77L;

    private final PublicationAssembler assembler = new PublicationAssembler();

    @Test
    @DisplayName("a message whose header is not a publication's of this version, or not consistent, is refused")
    void headers() {
        byte[] good = TotalsProtocol.messages(START, 1L, TotalsProtocol.WHOLE, new byte[] {1, 2, 3}).get(0);
        assertThat(PublicationAssembler.partOf(new UnsafeBuffer(good), 0, good.length)).isNotNull();
        assertThat(PublicationAssembler.partOf(new UnsafeBuffer(good), 0, TotalsProtocol.HEADER_LENGTH - 1))
                .as("short").isNull();
        assertThat(PublicationAssembler.partOf(new UnsafeBuffer(good), 0, TotalsProtocol.HEADER_LENGTH + 2))
                .as("its bytes run past the message").isNull();
        assertThat(refused(good, TotalsProtocol.TYPE_OFFSET, TotalsProtocol.SUBSCRIBE)).as("type").isNull();
        assertThat(refused(good, TotalsProtocol.VERSION_OFFSET, ReadBackProtocol.VERSION + 1)).as("version")
                .isNull();
        assertThat(refused(good, TotalsProtocol.KIND_OFFSET, 9)).as("kind").isNull();
        assertThat(refused(good, TotalsProtocol.TOTAL_OFFSET, -1)).as("a negative total").isNull();
        assertThat(refused(good, TotalsProtocol.TOTAL_OFFSET, 2)).as("past its total").isNull();
        assertThat(refused(good, TotalsProtocol.CHUNK_OFFSET_OFFSET, -1)).as("a negative start").isNull();
        assertThat(refused(good, TotalsProtocol.CHUNK_LENGTH_OFFSET, -1)).as("a negative length").isNull();
        assertThat(assembler.take(new UnsafeBuffer(good), 0, 5, true).kind())
                .isEqualTo(PublicationAssembler.Kind.NOTHING);
    }

    @Test
    @DisplayName("a whole publication in parts, then the changes in sequence; changes before a copy are nothing")
    void wholeThenChanges() {
        byte[] body = new byte[TotalsProtocol.CHUNK_LENGTH + 10];
        body[body.length - 1] = 9;
        assertThat(take(TotalsProtocol.messages(START, 1L, TotalsProtocol.CHANGES, new byte[] {1}), false).kind())
                .as("changes while no copy is held").isEqualTo(PublicationAssembler.Kind.NOTHING);
        List<byte[]> parts = TotalsProtocol.messages(START, 1L, TotalsProtocol.WHOLE, body);
        assertThat(parts).hasSize(2);
        assertThat(one(parts.get(0), false).kind()).isEqualTo(PublicationAssembler.Kind.NOTHING);
        PublicationAssembler.Result whole = one(parts.get(1), false);
        assertThat(whole.kind()).isEqualTo(PublicationAssembler.Kind.WHOLE);
        assertThat(whole.body()).isEqualTo(body);

        PublicationAssembler.Result changes = take(TotalsProtocol.messages(START, 2L, TotalsProtocol.CHANGES,
                new byte[] {4}), true);
        assertThat(changes.kind()).isEqualTo(PublicationAssembler.Kind.CHANGES);
        assertThat(changes.body()).containsExactly(4);
    }

    @Test
    @DisplayName("a skipped number, or another replica start, is a gap while a copy is held")
    void gaps() {
        take(TotalsProtocol.messages(START, 1L, TotalsProtocol.WHOLE, new byte[] {1}), false);
        PublicationAssembler.Result skipped = take(TotalsProtocol.messages(START, 3L, TotalsProtocol.CHANGES,
                new byte[] {1}), true);
        assertThat(skipped.kind()).isEqualTo(PublicationAssembler.Kind.GAP);
        assertThat(skipped.expected()).isEqualTo(2L);
        assertThat(skipped.sequence()).isEqualTo(3L);
        assertThat(take(TotalsProtocol.messages(START + 1, 2L, TotalsProtocol.CHANGES, new byte[] {1}), true).kind())
                .as("another start").isEqualTo(PublicationAssembler.Kind.GAP);
    }

    @Test
    @DisplayName("a lost part drops the publication: a whole one asks again, changes give nothing; reset drops it")
    void lostParts() {
        byte[] body = new byte[2 * TotalsProtocol.CHUNK_LENGTH + 5];
        List<byte[]> whole = TotalsProtocol.messages(START, 1L, TotalsProtocol.WHOLE, body);
        one(whole.get(0), false);
        assertThat(one(whole.get(2), false).kind()).as("the middle part lost")
                .isEqualTo(PublicationAssembler.Kind.LOST);
        assertThat(one(whole.get(1), false).kind()).as("no publication is being put together")
                .isEqualTo(PublicationAssembler.Kind.LOST);

        take(TotalsProtocol.messages(START, 2L, TotalsProtocol.WHOLE, new byte[] {1}), false);
        List<byte[]> changes = TotalsProtocol.messages(START, 3L, TotalsProtocol.CHANGES, body);
        one(changes.get(0), true);
        assertThat(one(changes.get(2), true).kind()).isEqualTo(PublicationAssembler.Kind.NOTHING);

        List<byte[]> again = TotalsProtocol.messages(START, 4L, TotalsProtocol.WHOLE, body);
        one(again.get(0), false);
        assembler.reset();
        assertThat(one(again.get(1), false).kind()).as("reset dropped what was put together")
                .isEqualTo(PublicationAssembler.Kind.LOST);
    }


    private PublicationAssembler.Result take(final List<byte[]> messages, final boolean held) {
        PublicationAssembler.Result last = PublicationAssembler.Result.NOTHING;
        for (final byte[] message : messages) {
            last = one(message, held);
        }
        return last;
    }

    private PublicationAssembler.Result one(final byte[] message, final boolean held) {
        return assembler.take(new UnsafeBuffer(message), 0, message.length, held);
    }

    private static PublicationAssembler.@Nullable Part refused(final byte[] good, final int offset, final int value) {
        byte[] bad = good.clone();
        new UnsafeBuffer(bad).putInt(offset, value);
        return PublicationAssembler.partOf(new UnsafeBuffer(bad), 0, bad.length);
    }
}
