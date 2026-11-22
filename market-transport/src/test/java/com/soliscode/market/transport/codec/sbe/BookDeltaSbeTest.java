/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import java.nio.ByteBuffer;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.transport.codec.sbe.generated.BookDeltaDecoder;
import com.soliscode.market.transport.codec.sbe.generated.BookDeltaEncoder;
import com.soliscode.market.transport.codec.sbe.generated.MessageHeaderDecoder;
import com.soliscode.market.transport.codec.sbe.generated.MessageHeaderEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Wire-format round-trip for the Feature 026 `BookDelta` SBE message
/// (template ID **10** — note: the original tech-design §3.1 reserved
/// ID 9 but it was already in use by `BustCorrectionEvent` from Feature 022,
/// so the assignment was bumped to 10 — see progress.md Phase 1+2 + Phase 6).
@Tag("unit")
class BookDeltaSbeTest {

    private MessageHeaderEncoder headerEncoder;
    private MessageHeaderDecoder headerDecoder;
    private BookDeltaEncoder encoder;
    private BookDeltaDecoder decoder;
    private UnsafeBuffer buffer;

    @BeforeEach
    void setUp() {
        headerEncoder = new MessageHeaderEncoder();
        headerDecoder = new MessageHeaderDecoder();
        encoder = new BookDeltaEncoder();
        decoder = new BookDeltaDecoder();
        buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
    }

    @Test
    @DisplayName("should assign template id 10 and schema id 1")
    void shouldAssignTemplateId10AndSchemaId1() {
        // Tech-design §3.1 listed ID 9 — actual is 10 due to Feature 022 conflict.
        assertThat(BookDeltaEncoder.TEMPLATE_ID).isEqualTo(10);
        assertThat(BookDeltaDecoder.TEMPLATE_ID).isEqualTo(10);
        assertThat(BookDeltaEncoder.SCHEMA_ID).isEqualTo(1);
        assertThat(BookDeltaEncoder.BLOCK_LENGTH).isEqualTo(16);
    }

    @Test
    @DisplayName("should round trip single entry add bid level")
    void shouldRoundTripSingleEntryAddBidLevel() {
        encoder.wrapAndApplyHeader(buffer, 0, headerEncoder);
        encoder.instrumentId(42);
        encoder.sequenceNumber(1L);
        BookDeltaEncoder.EntriesEncoder entries = encoder.entriesCount(1);
        entries.next()
                .side((short) 0)            // 0 = Buy
                .updateAction((short) 0)    // 0 = ADD
                .price(100_0000L)
                .quantity(50L)
                .orderCount(3);

        // Decode header first to position the body decoder.
        headerDecoder.wrap(buffer, 0);
        assertThat(headerDecoder.templateId()).isEqualTo(10);
        assertThat(headerDecoder.schemaId()).isEqualTo(1);
        decoder.wrap(buffer, MessageHeaderDecoder.ENCODED_LENGTH,
                headerDecoder.blockLength(), headerDecoder.version());

        assertThat(decoder.instrumentId()).isEqualTo(42);
        assertThat(decoder.sequenceNumber()).isEqualTo(1L);

        BookDeltaDecoder.EntriesDecoder de = decoder.entries();
        assertThat(de.count()).isEqualTo(1);
        de.next();
        assertThat(de.side()).isEqualTo((short) 0);
        assertThat(de.updateAction()).isEqualTo((short) 0);
        assertThat(de.price()).isEqualTo(100_0000L);
        assertThat(de.quantity()).isEqualTo(50L);
        assertThat(de.orderCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("should round trip multiple entries mixed sides and actions")
    void shouldRoundTripMultipleEntriesMixedSidesAndActions() {
        encoder.wrapAndApplyHeader(buffer, 0, headerEncoder);
        encoder.instrumentId(7);
        encoder.sequenceNumber(123L);
        BookDeltaEncoder.EntriesEncoder entries = encoder.entriesCount(3);

        // Bid ADD at 99.50
        entries.next().side((short) 0).updateAction((short) 0)
                .price(99_5000L).quantity(10L).orderCount(1);
        // Bid MODIFY at 99.50 (qty change)
        entries.next().side((short) 0).updateAction((short) 1)
                .price(99_5000L).quantity(15L).orderCount(2);
        // Ask DELETE at 100.50 (qty=0)
        entries.next().side((short) 1).updateAction((short) 2)
                .price(100_5000L).quantity(0L).orderCount(0);

        headerDecoder.wrap(buffer, 0);
        decoder.wrap(buffer, MessageHeaderDecoder.ENCODED_LENGTH,
                headerDecoder.blockLength(), headerDecoder.version());

        assertThat(decoder.instrumentId()).isEqualTo(7);
        assertThat(decoder.sequenceNumber()).isEqualTo(123L);

        BookDeltaDecoder.EntriesDecoder de = decoder.entries();
        assertThat(de.count()).isEqualTo(3);

        de.next();
        assertThat(de.side()).isEqualTo((short) 0);
        assertThat(de.updateAction()).isEqualTo((short) 0);
        assertThat(de.price()).isEqualTo(99_5000L);
        assertThat(de.quantity()).isEqualTo(10L);
        assertThat(de.orderCount()).isEqualTo(1);

        de.next();
        assertThat(de.side()).isEqualTo((short) 0);
        assertThat(de.updateAction()).isEqualTo((short) 1);
        assertThat(de.quantity()).isEqualTo(15L);
        assertThat(de.orderCount()).isEqualTo(2);

        de.next();
        assertThat(de.side()).isEqualTo((short) 1);
        assertThat(de.updateAction()).isEqualTo((short) 2);
        assertThat(de.price()).isEqualTo(100_5000L);
        assertThat(de.quantity()).isZero();
        assertThat(de.orderCount()).isZero();
    }

    @Test
    @DisplayName("should round trip empty delta zero entries")
    void shouldRoundTripEmptyDeltaZeroEntries() {
        encoder.wrapAndApplyHeader(buffer, 0, headerEncoder);
        encoder.instrumentId(99);
        encoder.sequenceNumber(0L);
        encoder.entriesCount(0);

        headerDecoder.wrap(buffer, 0);
        decoder.wrap(buffer, MessageHeaderDecoder.ENCODED_LENGTH,
                headerDecoder.blockLength(), headerDecoder.version());

        assertThat(decoder.instrumentId()).isEqualTo(99);
        assertThat(decoder.sequenceNumber()).isZero();
        assertThat(decoder.entries().count()).isZero();
    }

    @Test
    @DisplayName("should disambiguate from bust correction event template 9")
    void shouldDisambiguateFromBustCorrectionEventTemplate9() {
        // Sanity: BookDelta is template ID 10; BustCorrectionEvent kept its
        // original ID 9 (Feature 022). A consumer dispatching on templateId
        // must distinguish the two.
        encoder.wrapAndApplyHeader(buffer, 0, headerEncoder);
        encoder.instrumentId(1);
        encoder.sequenceNumber(1L);
        encoder.entriesCount(0);

        headerDecoder.wrap(buffer, 0);
        assertThat(headerDecoder.templateId())
                .isEqualTo(BookDeltaDecoder.TEMPLATE_ID)
                .isNotEqualTo(9);
    }
}
