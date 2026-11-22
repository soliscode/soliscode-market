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

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.transport.codec.sbe.generated.BustCorrectionEventEncoder;
import com.soliscode.market.transport.codec.sbe.generated.MessageHeaderEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/// Feature 026 carry-over (g): wrapper round-trip tests for
/// `BookDeltaCodec` and its decode-side flyweight. Complements the lower-
/// level `BookDeltaSbeTest` (Phase 6) which exercises the generated
/// encoder/decoder directly.
@Tag("unit")
class BookDeltaCodecTest {

    private BookDeltaCodec codec;
    private ByteBuffer buffer;

    /// Builder-style mutable `BookDelta` for test input. Uses parallel
    /// arrays to mirror the flyweight's layout without pulling in the
    /// matching-side `MutableBookDelta`.
    private static final class TestBookDelta implements BookDelta {
        long sequenceNumber;
        int instrumentId;
        int entryCount;
        final int[] sides;
        final int[] updateActions;
        final long[] prices;
        final long[] quantities;
        final int[] orderCounts;

        TestBookDelta(final int maxEntries) {
            this.sides = new int[maxEntries];
            this.updateActions = new int[maxEntries];
            this.prices = new long[maxEntries];
            this.quantities = new long[maxEntries];
            this.orderCounts = new int[maxEntries];
        }

        @Override public long sequenceNumber()          { return sequenceNumber; }
        @Override public int instrumentId()             { return instrumentId; }
        @Override public int entryCount()               { return entryCount; }
        @Override public int side(final int e)                { return sides[e]; }
        @Override public long price(final int e)              { return prices[e]; }
        @Override public long quantity(final int e)           { return quantities[e]; }
        @Override public int updateAction(final int e)        { return updateActions[e]; }
        @Override public int orderCount(final int e)          { return orderCounts[e]; }
    }

    @BeforeEach
    void setUp() {
        codec = new BookDeltaCodec(/*maxEntries=*/32);
        buffer = ByteBuffer.allocate(1024);
    }

    @Test
    @DisplayName("should round trip single entry")
    void shouldRoundTripSingleEntry() {
        TestBookDelta in = new TestBookDelta(8);
        in.instrumentId = 42;
        in.sequenceNumber = 1L;
        in.entryCount = 1;
        in.sides[0] = 0;             // Buy
        in.updateActions[0] = 0;     // ADD
        in.prices[0] = 100_0000L;
        in.quantities[0] = 50L;
        in.orderCounts[0] = 3;

        int bytesWritten = codec.encode(in, buffer, 0);
        assertThat(bytesWritten).isPositive();

        BookDelta out = codec.decode(buffer, 0);
        assertThat(out.instrumentId()).isEqualTo(42);
        assertThat(out.sequenceNumber()).isEqualTo(1L);
        assertThat(out.entryCount()).isEqualTo(1);
        assertThat(out.side(0)).isZero();
        assertThat(out.updateAction(0)).isZero();
        assertThat(out.price(0)).isEqualTo(100_0000L);
        assertThat(out.quantity(0)).isEqualTo(50L);
        assertThat(out.orderCount(0)).isEqualTo(3);
    }

    @Test
    @DisplayName("should round trip multiple entries mixed sides and actions")
    void shouldRoundTripMultipleEntriesMixedSidesAndActions() {
        TestBookDelta in = new TestBookDelta(8);
        in.instrumentId = 7;
        in.sequenceNumber = 123L;
        in.entryCount = 3;
        // Bid ADD 99.50 / 10
        in.sides[0] = 0; in.updateActions[0] = 0;
        in.prices[0] = 99_5000L; in.quantities[0] = 10L; in.orderCounts[0] = 1;
        // Bid MODIFY 99.50 / 15
        in.sides[1] = 0; in.updateActions[1] = 1;
        in.prices[1] = 99_5000L; in.quantities[1] = 15L; in.orderCounts[1] = 2;
        // Ask DELETE 100.50 / 0
        in.sides[2] = 1; in.updateActions[2] = 2;
        in.prices[2] = 100_5000L; in.quantities[2] = 0L; in.orderCounts[2] = 0;

        codec.encode(in, buffer, 0);
        BookDelta out = codec.decode(buffer, 0);

        assertThat(out.entryCount()).isEqualTo(3);
        assertThat(out.side(0)).isZero();
        assertThat(out.updateAction(0)).isZero();
        assertThat(out.price(1)).isEqualTo(99_5000L);
        assertThat(out.quantity(1)).isEqualTo(15L);
        assertThat(out.side(2)).isEqualTo(1);
        assertThat(out.updateAction(2)).isEqualTo(2);
        assertThat(out.quantity(2)).isZero();
    }

    @Test
    @DisplayName("should round trip empty delta zero entries")
    void shouldRoundTripEmptyDeltaZeroEntries() {
        TestBookDelta in = new TestBookDelta(8);
        in.instrumentId = 99;
        in.sequenceNumber = 0L;
        in.entryCount = 0;

        codec.encode(in, buffer, 0);
        BookDelta out = codec.decode(buffer, 0);

        assertThat(out.instrumentId()).isEqualTo(99);
        assertThat(out.sequenceNumber()).isZero();
        assertThat(out.entryCount()).isZero();
    }

    @Test
    @DisplayName("should reuse flyweight decode returns same reference")
    void shouldReuseFlyweightDecodeReturnsSameReference() {
        // Zero-allocation contract: repeated decodes reuse the flyweight;
        // callers that need to retain data must copy it before the next
        // decode (documented on BookDeltaCodec.decode).
        TestBookDelta in = new TestBookDelta(8);
        in.instrumentId = 1;
        in.sequenceNumber = 1L;
        in.entryCount = 0;

        codec.encode(in, buffer, 0);
        BookDelta first = codec.decode(buffer, 0);
        BookDelta second = codec.decode(buffer, 0);
        assertThat(first).isSameAs(second);
    }

    @Test
    @DisplayName("should decode at non zero offset")
    void shouldDecodeAtNonZeroOffset() {
        TestBookDelta in = new TestBookDelta(8);
        in.instrumentId = 55;
        in.sequenceNumber = 77L;
        in.entryCount = 1;
        in.sides[0] = 1;
        in.updateActions[0] = 2;
        in.prices[0] = 200_0000L;
        in.quantities[0] = 0L;

        int offset = 128;
        codec.encode(in, buffer, offset);

        BookDelta out = codec.decode(buffer, offset);
        assertThat(out.instrumentId()).isEqualTo(55);
        assertThat(out.sequenceNumber()).isEqualTo(77L);
        assertThat(out.side(0)).isEqualTo(1);
        assertThat(out.updateAction(0)).isEqualTo(2);
        assertThat(out.price(0)).isEqualTo(200_0000L);
    }

    @Test
    @DisplayName("should reject decode of wrong template id")
    void shouldRejectDecodeOfWrongTemplateId() {
        // Write a BustCorrectionEvent (template 9) header then try to
        // decode it as a BookDelta (template 10). Codec must reject it
        // rather than returning garbage from a misaligned read.
        var busted = new BustCorrectionEventEncoder();
        var hdr = new MessageHeaderEncoder();
        var agronaBuf = new UnsafeBuffer(buffer);
        busted.wrapAndApplyHeader(agronaBuf, 0, hdr);
        busted.eventType((short) 4);
        busted.correctionType((short) 0);
        busted.sessionId(1);
        busted.instrumentId(1);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> codec.decode(buffer, 0))
                .withMessageContaining("templateId=10");
    }

    @Test
    @DisplayName("flyweight should truncate entries above max entries")
    void flyweightShouldTruncateEntriesAboveMaxEntries() {
        BookDeltaCodec small = new BookDeltaCodec(/*maxEntries=*/2);
        ByteBuffer buf = ByteBuffer.allocate(1024);

        TestBookDelta in = new TestBookDelta(8);
        in.instrumentId = 1;
        in.sequenceNumber = 1L;
        in.entryCount = 4;
        for (int i = 0; i < 4; i++) {
            in.sides[i] = 0;
            in.updateActions[i] = 0;
            in.prices[i] = 100_0000L + i * 100L;
            in.quantities[i] = 10L + i;
        }

        // Encode uses a separate, larger codec so the wire still carries 4.
        codec.encode(in, buf, 0);

        // Decode with the small codec silently caps entryCount at the
        // flyweight's maxEntries. Matches `FlyweightBookDelta` javadoc
        // ("Entries past maxEntries are silently truncated").
        BookDelta out = small.decode(buf, 0);
        assertThat(out.entryCount()).isEqualTo(2);
        assertThat(out.price(0)).isEqualTo(100_0000L);
        assertThat(out.price(1)).isEqualTo(100_0100L);
    }
}
