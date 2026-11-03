package com.soliscode.market.transport.codec.sbe;

import org.agrona.concurrent.UnsafeBuffer;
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
    void aCommand_roundTrips_withItsNumberAndTime_andADealerIdOver16Bits() {
        RfqCommandCodec codec = new RfqCommandCodec();
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(2, 0x10000007, 1, 3, 0xFF, 42L, 77L, 9,
                101_000_000_000L, 102_000_000_000L, 5_000L, 6_000L, 7_000L, 1_700_000_000_123L, 0x10000007,
                88L, 12, 0L, 0L);

        int length = codec.encode(in, 1234L, 1_700_000_000_999L, buffer, 8);
        RfqCommandCodec.Logged out = codec.decode(buffer, 8);

        assertThat(length).isEqualTo(RfqCommandCodec.LENGTH);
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
    }

    @Test
    void anEvent_roundTrips_withANegativeSide_itsParticipant_tradeId_andText() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.RESPONSE_REJECTED, 0x10000003, 99, 42L,
                77L, 9, -1, 101_000_000_000L, 5_000L, 102_000_000_000L, 5_000L, 4_000L, 1_700_000_000_123L, 0, 31L,
                12, (15L << 59) | (3L << 20) | 1, "Venue restarted");

        int length = codec.encode(in, buffer, 16);
        RfqEventCodec.Journaled out = codec.decode(buffer, 16);

        assertThat(length).isGreaterThan(0).isLessThanOrEqualTo(RfqEventCodec.MAX_LENGTH);
        assertThat(out).isEqualTo(in);
    }

    @Test
    void anEvent_withoutQuoteType_keepsMinusOne() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.RFQ_ENDED, 5, 6, 1L, 0L, 0, 0, 0L, 0L,
                0L, 0L, 0L, 0L, -1, 0L, 0, 0L, "");

        codec.encode(in, buffer, 0);

        assertThat(codec.decode(buffer, 0)).isEqualTo(in);
    }

    @Test
    void aLongText_isCut_toTheLimit() {
        RfqEventCodec codec = new RfqEventCodec();
        String text = "x".repeat(5_000);
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.RFQ_ENDED, 5, 6, 1L, 0L, 0, 0, 0L, 0L,
                0L, 0L, 0L, 0L, -1, 0L, 0, 0L, text);

        int length = codec.encode(in, buffer, 0);

        assertThat(length).isLessThanOrEqualTo(RfqEventCodec.MAX_LENGTH);
        assertThat(text).startsWith(codec.decode(buffer, 0).text());
    }
}
