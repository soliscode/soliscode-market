/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import java.util.List;

import org.agrona.ExpandableArrayBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.transport.codec.sbe.generated.RfqCommandDecoder;
import com.soliscode.market.transport.codec.sbe.generated.RfqEventEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR 067 (T-0617, schema version 21): a trade leg's notional basis, an instrument's terms carrying it, the
/// day cut's venue command id on its command and marker, and the journal-only `VENUE_COMMAND_TAKEN` record survive
/// the RFQ codecs; a basis the codecs cannot read is refused.
@Tag("unit")
class RfqOutputFieldsCodecTest {

    private static final NotionalBasis PAR = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 1_000L);
    private static final long VENUE_ID = (12L << 51) | 99L;

    private final RfqCommandCodec commands = new RfqCommandCodec();
    private final RfqEventCodec events = new RfqEventCodec();
    private final ExpandableArrayBuffer buffer = new ExpandableArrayBuffer(64);

    private static RfqInstrumentTerms terms(final NotionalBasis basis) {
        return new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS, RfqDealerFeedback.TRADED_AWAY, true, 0L,
                RfqQuoteLife.PAST_CLOSE, 5, 1, 1, false, false, RfqWindowType.TIMER, 30_000L, 1,
                RfqInstrumentTerms.EVERY_DEALER, List.of(), basis);
    }

    private static RfqCommandCodec.Facts facts(final RfqInstrumentTerms terms) {
        return new RfqCommandCodec.Facts("REQ", "", "", false, terms, List.of(), false, List.of(), 0L,
                RfqCommand.RISK_PASS, "", RfqCommand.BLOCKED_SCOPE_NONE, 0, null);
    }

    private static RfqCommandCodec.Logged command(final int type, final long rfqId, final long quantity,
            final List<RfqCommandCodec.Line> lines, final RfqCommandCodec.Facts facts) {
        return new RfqCommandCodec.Logged(type, 3, 0, 0, 1, rfqId, 0L, 9, 0L, 0L, 0L, 0L, quantity, 0L, 0, 0L, 12, 7L,
                1_700_000_000_000L, 4, List.of(), 31, lines, RfqCommand.RESPONSE_SIDE_NONE, facts);
    }

    private RfqCommandCodec.Logged roundTrip(final RfqCommandCodec.Logged in) {
        int length = commands.encode(in, in.seqNo(), in.timestampMs(), buffer, 0);
        assertThat(length).isEqualTo(RfqCommandCodec.length(in));
        RfqCommandCodec.Logged out = commands.decode(buffer, 0, length);
        assertThat(out).isEqualTo(in);
        return out;
    }

    private static RfqEventCodec.Journaled event(final int type, final long tradeId, final NotionalBasis basis) {
        return new RfqEventCodec.Journaled(type, type == RfqEvent.TRADE_EXECUTED ? 7 : 0, 0, 42L, 77L, 9, 1, 101L,
                10L, 0L, 0L, 0L, 0L, -1, 0L, 3, tradeId, "", 31, 1_700_000_000_000L, RfqEventCodec.SCHEMA_VERSION, 0, 0,
                0, 0L, 0L, 0L, 0L, 0, 0, 0, 0L, 0L, 0, 0, 0L, 0L, basis.priceBasis(), basis.multiplier());
    }

    @Test
    @DisplayName("a request's terms and each line's terms keep the instrument's notional basis")
    void aRequestsTermsAndEachLinesTermsKeepTheNotionalBasis() {
        RfqCommandCodec.Logged single = roundTrip(command(RfqCommandType.QUOTE_REQUEST.wireValue(), 42L, 100L,
                List.of(), facts(terms(PAR))));
        assertThat(single.instrumentTerms()).isNotNull().extracting(RfqInstrumentTerms::notionalBasis).isEqualTo(PAR);

        NotionalBasis lots = new NotionalBasis(PriceBasis.PER_UNIT, 50L);
        List<RfqCommandCodec.Line> lines = List.of(
                new RfqCommandCodec.Line(11L, 9, 0, 1_000L, 0L, 1, 31, List.of(), 1, terms(lots)),
                new RfqCommandCodec.Line(12L, 10, 1, 2_000L, 0L, 0, 0, List.of(), 2, terms(NotionalBasis.DEFAULT)));
        RfqCommandCodec.Logged list = roundTrip(command(RfqCommandType.QUOTE_REQUEST.wireValue(), 0L, 0L, lines,
                RfqCommandCodec.Facts.NONE));
        assertThat(list.lineInstrumentTerms(0)).isNotNull().extracting(RfqInstrumentTerms::notionalBasis)
                .isEqualTo(lots);
        assertThat(list.lineInstrumentTerms(1)).isNotNull().extracting(RfqInstrumentTerms::notionalBasis)
                .isEqualTo(NotionalBasis.DEFAULT);
    }

    @Test
    @DisplayName("terms with an unknown price basis code or a multiplier below one are refused on read")
    void termsWithAnUnknownBasisAreRefused() {
        int length = commands.encode(command(1, 0L, 0L, List.of(), facts(terms(PAR))), 1L, 2L, buffer, 0);
        int termsAt = RfqCommandCodec.PREFIX_LENGTH + RfqCommandDecoder.BLOCK_LENGTH
                + 2 * RfqCommandDecoder.NamedDealersDecoder.HEADER_SIZE + RfqCommandDecoder.TermsDecoder.HEADER_SIZE;
        buffer.putByte(termsAt + 48, (byte) 7);
        assertThatThrownBy(() -> commands.decode(buffer, 0, length)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("price basis code 7");

        buffer.putByte(termsAt + 48, (byte) RfqEventCodec.PRICE_BASIS_PER_UNIT);
        buffer.putLong(termsAt + 40, 0L);
        assertThatThrownBy(() -> commands.decode(buffer, 0, length)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("contract multiplier 0");
    }

    @Test
    @DisplayName("a day cut keeps its venue command id in its RFQ id")
    void aDayCutKeepsItsVenueCommandId() {
        RfqCommandCodec.Logged out = roundTrip(command(RfqCommandType.EOD_CUT.wireValue(), VENUE_ID, 20_261_209L,
                List.of(), RfqCommandCodec.Facts.NONE));

        assertThat(out.rfqId()).isEqualTo(VENUE_ID);
        assertThat(out.quantity()).isEqualTo(20_261_209L);
    }

    @Test
    @DisplayName("a trade leg keeps its notional basis; the marker and the venue command record keep the id")
    void aTradeLegKeepsItsBasisAndTheMarkerAndRecordKeepTheId() {
        for (final RfqEventCodec.Journaled in : List.of(event(RfqEvent.TRADE_EXECUTED, 5L, PAR),
                event(RfqEvent.EOD_CUT, VENUE_ID, NotionalBasis.DEFAULT),
                event(RfqEvent.VENUE_COMMAND_TAKEN, VENUE_ID, NotionalBasis.DEFAULT))) {
            events.encode(in, buffer, 3);
            RfqEvent out = events.decode(buffer, 3);

            assertThat(out).isEqualTo(in);
            assertThat(out.notionalBasis()).isEqualTo(in.notionalBasis());
            assertThat(out.tradeId()).isEqualTo(in.tradeId());
        }
        assertThat(RfqEvent.VENUE_COMMAND_TAKEN).as("a type of its own").isEqualTo(20);
    }

    @Test
    @DisplayName("an event without a basis of its own is written and read on the default basis")
    void anEventWithoutABasisReadsTheDefault() {
        RfqEvent plain = new RfqEvent() {
            @Override public int eventType() { return RfqEvent.RFQ_ENDED; }
            @Override public int targetSessionId() { return 5; }
            @Override public int status() { return 6; }
            @Override public long rfqId() { return 1L; }
            @Override public long quoteId() { return 0L; }
            @Override public int instrumentId() { return 0; }
            @Override public int side() { return 0; }
            @Override public long price() { return 0L; }
            @Override public long quantity() { return 0L; }
        };
        events.encode(plain, buffer, 0);

        RfqEvent out = events.decode(buffer, 0);
        assertThat(out.priceBasis()).isEqualTo(PriceBasis.PER_UNIT);
        assertThat(out.multiplier()).isOne();
        assertThat(out.notionalBasis()).isSameAs(NotionalBasis.DEFAULT);
    }

    @Test
    @DisplayName("an event with an unknown price basis code or a multiplier below one is refused on read")
    void anEventWithAnUnknownBasisIsRefused() {
        events.encode(event(RfqEvent.TRADE_EXECUTED, 5L, PAR), buffer, 0);
        RfqEventEncoder raw = new RfqEventEncoder().wrap(buffer, RfqEventCodec.PREFIX_LENGTH);
        raw.priceBasis((short) 0);
        assertThatThrownBy(() -> events.decode(buffer, 0)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("price basis code 0");

        raw.priceBasis((short) RfqEventCodec.PRICE_BASIS_PERCENT_OF_PAR).multiplier(0L);
        assertThatThrownBy(() -> events.decode(buffer, 0)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("contract multiplier 0");
    }

    @Test
    @DisplayName("each price basis has a fixed wire code")
    void eachPriceBasisHasAFixedWireCode() {
        assertThat(RfqEventCodec.priceBasisCode(PriceBasis.PER_UNIT)).isEqualTo(1);
        assertThat(RfqEventCodec.priceBasisCode(PriceBasis.PERCENT_OF_PAR)).isEqualTo(2);
        for (final PriceBasis basis : PriceBasis.values()) {
            assertThat(RfqEventCodec.priceBasisOf(RfqEventCodec.priceBasisCode(basis))).isEqualTo(basis);
        }
    }
}
