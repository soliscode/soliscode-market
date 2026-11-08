package com.soliscode.market.transport.codec.sbe;

import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 048 (T-0306): every field of an RFQ command and an RFQ event survives the SBE form the
/// RFQ command log and event journal keep, including the values the old layout truncated.
@Tag("unit")
class RfqCodecsTest {

    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[RfqEventCodec.MAX_LENGTH + 64]);

    @Test
    @DisplayName("a command round trips with its number and time and a dealer id over 16 bits")
    void aCommandRoundTripsWithItsNumberAndTimeAndADealerIdOver16Bits() {
        RfqCommandCodec codec = new RfqCommandCodec();
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(2, 0x10000007, 1, 3, 0xFF, 42L, 77L, 9,
                101_000_000_000L, 102_000_000_000L, 5_000L, 6_000L, 7_000L, 1_700_000_000_123L, 0x10000007,
                88L, 12, 0L, 0L, 0, List.of(), 31);

        int length = codec.encode(in, 1234L, 1_700_000_000_999L, buffer, 8);
        RfqCommandCodec.Logged out = codec.decode(buffer, 8, length);

        assertThat(length).isEqualTo(RfqCommandCodec.length(0));
        assertThat(out.commandType()).isEqualTo(2);
        assertThat(out.sessionId()).isEqualTo(0x10000007);
        assertThat(out.side()).isEqualTo(1);
        assertThat(out.timerType()).isEqualTo(3);
        assertThat(out.quoteType()).isEqualTo(0xFF);
        assertThat(out.rfqId()).isEqualTo(42L);
        assertThat(out.quoteId()).isEqualTo(77L);
        assertThat(out.instrumentId()).isEqualTo(9);
        assertThat(out.bidPrice()).isEqualTo(101_000_000_000L);
        assertThat(out.askPrice()).isEqualTo(102_000_000_000L);
        assertThat(out.bidQuantity()).isEqualTo(5_000L);
        assertThat(out.askQuantity()).isEqualTo(6_000L);
        assertThat(out.quantity()).isEqualTo(7_000L);
        assertThat(out.expireTimeMs()).isEqualTo(1_700_000_000_123L);
        assertThat(out.dealerId()).isEqualTo(0x10000007);
        assertThat(out.requestRef()).isEqualTo(88L);
        assertThat(out.participantId()).isEqualTo(12);
        assertThat(out.seqNo()).isEqualTo(1234L);
        assertThat(out.timestampMs()).isEqualTo(1_700_000_000_999L);
        assertThat(out.accountId()).isEqualTo(31);
    }

    @Test
    @DisplayName("an event round trips with a negative side its participant trade id and text")
    void anEventRoundTripsWithANegativeSideItsParticipantTradeIdAndText() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.RESPONSE_REJECTED, 0x10000003, 99, 42L,
                77L, 9, -1, 101_000_000_000L, 5_000L, 102_000_000_000L, 5_000L, 4_000L, 1_700_000_000_123L, 0, 31L,
                12, (15L << 59) | (3L << 20) | 1, "Venue restarted", 44, 1_700_000_000_555L);

        int length = codec.encode(in, buffer, 16);
        RfqEvent out = codec.decode(buffer, 16);

        assertThat(length).isGreaterThan(0).isLessThanOrEqualTo(RfqEventCodec.MAX_EVENT_LENGTH);
        assertThat(out).isEqualTo(versioned(in, RfqEventCodec.BEST_EXECUTION_VERSION));
    }

    @Test
    @DisplayName("an event without quote type keeps minus one")
    void anEventWithoutQuoteTypeKeepsMinusOne() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.RFQ_ENDED, 5, 6, 1L, 0L, 0, 0, 0L, 0L,
                0L, 0L, 0L, 0L, -1, 0L, 0, 0L, "", 0, 0L);

        codec.encode(in, buffer, 0);

        assertThat(codec.decode(buffer, 0)).isEqualTo(versioned(in, RfqEventCodec.BEST_EXECUTION_VERSION));
    }

    @Test
    @DisplayName("a long text is cut to the limit")
    void aLongTextIsCutToTheLimit() {
        RfqEventCodec codec = new RfqEventCodec();
        String text = "x".repeat(5_000);
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.RFQ_ENDED, 5, 6, 1L, 0L, 0, 0, 0L, 0L,
                0L, 0L, 0L, 0L, -1, 0L, 0, 0L, text, 0, 0L);

        int length = codec.encode(in, buffer, 0);

        assertThat(length).isLessThanOrEqualTo(RfqEventCodec.MAX_EVENT_LENGTH);
        assertThat(text).startsWith(codec.decode(buffer, 0).text());
    }

    @Test
    @DisplayName("a quote request round trips with its firm and the dealer firms it names")
    void aQuoteRequestRoundTripsWithItsFirmAndTheDealerFirmsItNames() {
        RfqCommandCodec codec = new RfqCommandCodec();
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(1, 3, 0, 0, 1, 42L, 0L, 9, 0L, 0L, 0L, 0L,
                1_000L, 0L, 0, 0L, 12, 0L, 0L, 7, List.of(2, 5, 11), 0);

        int length = codec.encode(in, 5L, 1_700_000_000_000L, buffer, 8);
        RfqCommandCodec.Logged out = codec.decode(buffer, 8, length);

        assertThat(length).isEqualTo(RfqCommandCodec.length(3));
        assertThat(out.firmId()).isEqualTo(7);
        assertThat(out.namedDealerCount()).isEqualTo(3);
        assertThat(out.namedDealers()).containsExactly(2, 5, 11);
        assertThat(out.seqNo()).isEqualTo(5L);
        assertThat(out.participantId()).isEqualTo(12);
    }

    @Test
    @DisplayName("an entry written under version 9 the block alone reads as naming none firm 0")
    void anEntryWrittenUnderVersion9TheBlockAloneReadsAsNamingNoneFirm0() {
        RfqCommandCodec codec = new RfqCommandCodec();
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(1, 3, 0, 0, 1, 42L, 0L, 9, 0L, 0L, 0L, 0L,
                1_000L, 0L, 0, 0L, 12, 0L, 0L, 0, List.of(), 0);
        codec.encode(in, 5L, 1_700_000_000_000L, buffer, 8);
        // Version 9 wrote the 112-byte block with 0 in the padding where firmId now is, and no group.
        UnsafeBuffer v9 = new UnsafeBuffer(new byte[RfqCommandCodec.VERSION_9_LENGTH]);
        v9.putBytes(0, buffer, 8, RfqCommandCodec.VERSION_9_LENGTH);

        RfqCommandCodec.Logged out = codec.decode(v9, 0, RfqCommandCodec.VERSION_9_LENGTH);

        assertThat(out.firmId()).isZero();
        assertThat(out.accountId()).isZero();
        assertThat(out.namedDealerCount()).isZero();
        assertThat(out.rfqId()).isEqualTo(42L);
        assertThat(out.seqNo()).isEqualTo(5L);
        assertThat(out.timestampMs()).isEqualTo(1_700_000_000_000L);
    }

    /// T-0307: an event written by release 0.1.28 (schema version 9): no marker, the 96-byte block,
    /// then its text. It reads whole, its account and time 0.
    @Test
    @DisplayName("an event written under version 9 with text reads whole account and time 0")
    void anEventWrittenUnderVersion9WithTextReadsWholeAccountAndTime0() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.ENDED_RECORD, 0, 0, 42L, 7L, 9, 1,
                101_000_000_000L, 5_000L, 102_000_000_000L, 0L, 0L, 0L, -1, 0L, 12, 0L, "Venue restarted", 0, 0L);
        UnsafeBuffer v9 = version9Entry(codec, in);

        RfqEvent out = codec.decode(v9, 0);

        assertThat(out).isEqualTo(versioned(in, 9));
        assertThat(out.schemaVersion()).isEqualTo(9);
    }

    /// T-0309: `event` as read back from an entry written under `version`.
    static RfqEventCodec.Journaled versioned(final RfqEventCodec.Journaled event, final int version) {
        return new RfqEventCodec.Journaled(event.eventType(), event.targetSessionId(), event.status(),
                event.rfqId(), event.quoteId(), event.instrumentId(), event.side(), event.price(), event.quantity(),
                event.offerPrice(), event.bidSize(), event.offerSize(), event.expireTimeMs(), event.quoteType(),
                event.requestRef(), event.participantId(), event.tradeId(), event.text(), event.accountId(),
                event.transactTimeMs(), version);
    }

    /// The bytes release 0.1.28 wrote for `event`: its block (the first 96 bytes of today's, whose
    /// fields have the same offsets) and its text, without the marker.
    static UnsafeBuffer version9Entry(final RfqEventCodec codec, final RfqEvent event) {
        UnsafeBuffer encoded = new UnsafeBuffer(new byte[RfqEventCodec.MAX_LENGTH]);
        int length = codec.encode(event, encoded, 0);
        int block = RfqEventCodec.PREFIX_LENGTH;
        int text = block + com.soliscode.market.transport.codec.sbe.generated.RfqEventEncoder.BLOCK_LENGTH;
        int textLength = length - text;
        UnsafeBuffer v9 = new UnsafeBuffer(new byte[RfqEventCodec.VERSION_9_BLOCK_LENGTH + textLength]);
        v9.putBytes(0, encoded, block, RfqEventCodec.VERSION_9_BLOCK_LENGTH);
        v9.putBytes(RfqEventCodec.VERSION_9_BLOCK_LENGTH, encoded, text, textLength);
        return v9;
    }
}
