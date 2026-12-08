/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

        assertThat(length).isEqualTo(RfqCommandCodec.EMPTY_LENGTH).isEqualTo(RfqCommandCodec.length(in));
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
        assertThat(out).isEqualTo(versioned(in, RfqEventCodec.SCHEMA_VERSION));
    }

    @Test
    @DisplayName("an event without quote type keeps minus one")
    void anEventWithoutQuoteTypeKeepsMinusOne() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.RFQ_ENDED, 5, 6, 1L, 0L, 0, 0, 0L, 0L,
                0L, 0L, 0L, 0L, -1, 0L, 0, 0L, "", 0, 0L);

        codec.encode(in, buffer, 0);

        assertThat(codec.decode(buffer, 0)).isEqualTo(versioned(in, RfqEventCodec.SCHEMA_VERSION));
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

        assertThat(length).isEqualTo(RfqCommandCodec.length(in));
        assertThat(out.firmId()).isEqualTo(7);
        assertThat(out.namedDealerCount()).isEqualTo(3);
        assertThat(out.namedDealers()).containsExactly(2, 5, 11);
        assertThat(out.seqNo()).isEqualTo(5L);
        assertThat(out.participantId()).isEqualTo(12);
    }

    /// T-0355 (RQ-21): an RFQ list's command keeps every line, each with its own named firms.
    @Test
    @DisplayName("a list command round trips with every line and each lines named firms")
    void aListCommandRoundTripsWithEveryLineAndEachLinesNamedFirms() {
        RfqCommandCodec codec = new RfqCommandCodec();
        List<RfqCommandCodec.Line> lines = List.of(
                new RfqCommandCodec.Line(11L, 9, 0, 1_000L, 1_700_000_000_500L, 1, 31, List.of(2, 5), 1),
                new RfqCommandCodec.Line(12L, 10, 1, 2_000L, 0L, 0xFF, 0, List.of(), 3),
                new RfqCommandCodec.Line(13L, 12, 2, 3_000L, 0L, 0, 32, List.of(7), 4));
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(1, 3, 0, 0, 0xFF, 10L, 0L, 0, 0L, 0L, 0L, 0L,
                0L, 0L, 0x10000004, 0L, 12, 0L, 0L, 7, List.of(), 0, lines);

        int length = codec.encode(in, 5L, 1_700_000_000_000L, buffer, 8);
        RfqCommandCodec.Logged out = codec.decode(buffer, 8, length);

        assertThat(length).isEqualTo(RfqCommandCodec.length(in));
        assertThat(out.rfqId()).as("the list's id").isEqualTo(10L);
        assertThat(out.lines()).isEqualTo(lines);
        assertThat(out.lineCount()).isEqualTo(3);
        assertThat(out.lineRfqId(2)).isEqualTo(13L);
        assertThat(out.lineInstrumentId(1)).isEqualTo(10);
        assertThat(out.lineSide(2)).isEqualTo(2);
        assertThat(out.lineQuantity(1)).isEqualTo(2_000L);
        assertThat(out.lineExpireTimeMs(0)).isEqualTo(1_700_000_000_500L);
        assertThat(out.lineQuoteType(1)).isEqualTo(0xFF);
        assertThat(out.lineAccountId(2)).isEqualTo(32);
        assertThat(out.lineNumber(1)).as("T-0379: the line's place in the request").isEqualTo(3);
        assertThat(out.lineNamedDealerCount(0)).isEqualTo(2);
        assertThat(out.lineNamedDealer(0, 1)).isEqualTo(5);
        assertThat(out.dealerId()).isEqualTo(0x10000004);
        assertThat(out.firmId()).isEqualTo(7);
    }

    /// T-0355: a dealer's pass of several lines carries the lines' ids alone.
    @Test
    @DisplayName("a pass of several lines round trips with the lines ids")
    void aPassOfSeveralLinesRoundTripsWithTheLinesIds() {
        RfqCommandCodec codec = new RfqCommandCodec();
        List<RfqCommandCodec.Line> lines = List.of(
                new RfqCommandCodec.Line(11L, 0, 0, 0L, 0L, 0, 0, List.of(), 1),
                new RfqCommandCodec.Line(13L, 0, 0, 0L, 0L, 0, 0, List.of(), 2));
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(6, 0x10000001, 0, 0, 0, 10L, 0L, 0, 0L, 0L, 0L, 0L,
                0L, 0L, 0, 0L, 3, 0L, 0L, 0, List.of(), 0, lines);

        int length = codec.encode(in, 6L, 1_700_000_000_000L, buffer, 0);

        assertThat(codec.decode(buffer, 0, length).lines()).extracting(RfqCommandCodec.Line::rfqId)
                .containsExactly(11L, 13L);
        assertThat(codec.decode(buffer, 0, length).lineNumber(1)).isEqualTo(2);
    }

    /// T-0355, ADR 065: a single request's entry carries an empty lines group and reads as no lines.
    @Test
    @DisplayName("a single request entry has an empty lines group and reads as no lines")
    void aSingleRequestEntryHasAnEmptyLinesGroupAndReadsAsNoLines() {
        RfqCommandCodec codec = new RfqCommandCodec();
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(1, 3, 0, 0, 1, 42L, 0L, 9, 0L, 0L, 0L, 0L,
                1_000L, 0L, 0, 0L, 12, 0L, 0L, 7, List.of(2), 0);

        int length = codec.encode(in, 5L, 1_700_000_000_000L, buffer, 8);
        RfqCommandCodec.Logged out = codec.decode(buffer, 8, length);

        assertThat(length).isEqualTo(RfqCommandCodec.length(in));
        assertThat(out.lineCount()).isZero();
        assertThat(out.namedDealers()).containsExactly(2);
    }

    /// T-0355: an event's group fields round-trip.
    @Test
    @DisplayName("an events group fields round trip")
    void anEventsGroupFieldsRoundTrip() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.INVITATION, 0x10000001, 0, 11L, 0L, 9,
                0, 0L, 100L, 0L, 0L, 0L, 1_700_000_000_123L, 1, 0L, 4, 0L, "", 0, 0L, RfqEventCodec.SCHEMA_VERSION,
                2, 5);

        codec.encode(in, buffer, 0);
        RfqEvent out = codec.decode(buffer, 0);

        assertThat(out.groupIndex()).isEqualTo(2);
        assertThat(out.groupSize()).isEqualTo(5);
        assertThat(out).isEqualTo(in);
    }

    /// T-0313: the counterparty a message names round-trips at schema 13.
    @Test
    @DisplayName("an events counterparty round trips")
    void anEventsCounterpartyRoundTrips() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.TRADE_EXECUTED, 7, 0, 11L, 3L, 9,
                0, 100L, 10L, 0L, 0L, 0L, 0L, -1, 0L, 4, 55L, "", 0, 1_700_000_000_000L,
                RfqEventCodec.SCHEMA_VERSION, 0, 0, 12);

        codec.encode(in, buffer, 0);
        RfqEvent out = codec.decode(buffer, 0);

        assertThat(out.counterpartyId()).isEqualTo(12);
        assertThat(out).isEqualTo(in);
    }

    /// T-0357: a counter's price round-trips at schema 14.
    @Test
    @DisplayName("an events counter price round trips")
    void anEventsCounterPriceRoundTrips() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.STATUS_REPORT, 7, 0, 11L, 3L, 9,
                0, 0L, 10L, 101L, 0L, 10L, 0L, -1, 5L, 4, 0L, "Counter outstanding", 0, 0L,
                RfqEventCodec.SCHEMA_VERSION, 0, 0, 0, 100L);

        codec.encode(in, buffer, 0);
        RfqEvent out = codec.decode(buffer, 0);

        assertThat(out.counterPrice()).isEqualTo(100L);
        assertThat(out).isEqualTo(in);
    }

    /// T-0313: an entry of a schema version above the codec's own is refused, naming the version.
    @Test
    @DisplayName("an entry of a newer schema version is refused")
    void anEntryOfANewerSchemaVersionIsRefused() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.RFQ_ENDED, 5, 7, 11L, 0L, 9,
                0, 0L, 0L, 0L, 0L, 0L, 0L, -1, 0L, 4, 0L, "x", 0, 0L);
        codec.encode(in, buffer, 0);
        buffer.putByte(1, (byte) (RfqEventCodec.SCHEMA_VERSION + 1));

        assertThatThrownBy(() -> codec.decode(buffer, 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("schema version " + (RfqEventCodec.SCHEMA_VERSION + 1));
    }

    /// T-0312 (RQ-12): a hit's side round-trips.
    @Test
    @DisplayName("a responses side round trips")
    void aResponsesSideRoundTrips() {
        RfqCommandCodec codec = new RfqCommandCodec();
        RfqCommandCodec.Logged hit = new RfqCommandCodec.Logged(4, 3, 0, 0, 0xFF, 42L, 77L, 9, 0L, 0L, 0L, 0L,
                0L, 0L, 0, 88L, 12, 0L, 0L, 0, List.of(), 0, List.of(), RfqCommand.RESPONSE_SIDE_SELL);
        int length = codec.encode(hit, 6L, 1_700_000_000_000L, buffer, 8);
        assertThat(codec.decode(buffer, 8, length).responseSide()).isEqualTo(RfqCommand.RESPONSE_SIDE_SELL);
    }

    /// ADR 065 (T-0310): a command-log entry written before entries carried their version (schema 9 to
    /// 18: the block first, whose first byte is a command type) is refused, never misread.
    @Test
    @DisplayName("a command entry without a version is refused")
    void aCommandEntryWithoutAVersionIsRefused() {
        RfqCommandCodec codec = new RfqCommandCodec();
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(1, 3, 0, 0, 1, 42L, 0L, 9, 0L, 0L, 0L, 0L,
                1_000L, 0L, 0, 0L, 12, 0L, 0L, 0, List.of(), 0);
        int length = codec.encode(in, 5L, 1_700_000_000_000L, buffer, 8);
        // As versions 9 to 18 wrote it: the block from its first byte, the command type.
        UnsafeBuffer old = new UnsafeBuffer(new byte[length]);
        old.putBytes(0, buffer, 8 + RfqCommandCodec.PREFIX_LENGTH, length - RfqCommandCodec.PREFIX_LENGTH);

        assertThatThrownBy(() -> codec.decode(old, 0, length - RfqCommandCodec.PREFIX_LENGTH))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("without a schema version")
                .hasMessageContaining("only version " + RfqCommandCodec.SCHEMA_VERSION);
        assertThatThrownBy(() -> codec.decode(old, 0, 1)).isInstanceOf(IllegalStateException.class);
    }

    /// ADR 065: a command-log entry of another schema version, older or newer, is refused, naming it.
    @Test
    @DisplayName("a command entry of another version is refused naming it")
    void aCommandEntryOfAnotherVersionIsRefusedNamingIt() {
        RfqCommandCodec codec = new RfqCommandCodec();
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(1, 3, 0, 0, 1, 42L, 0L, 9, 0L, 0L, 0L, 0L,
                1_000L, 0L, 0, 0L, 12, 0L, 0L, 0, List.of(), 0);
        int length = codec.encode(in, 5L, 1_700_000_000_000L, buffer, 0);

        for (final int version : new int[] {18, RfqCommandCodec.SCHEMA_VERSION + 1}) {
            buffer.putByte(1, (byte) version);
            assertThatThrownBy(() -> codec.decode(buffer, 0, length))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("schema version " + version);
        }
    }

    /// ADR 065 (T-0310): an event written by release 0.1.28 (schema version 9: no marker, the block
    /// first) is refused, as is one of any other version than the codec's.
    @Test
    @DisplayName("an event without a version or of another version is refused")
    void anEventWithoutAVersionOrOfAnotherVersionIsRefused() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.ENDED_RECORD, 0, 0, 42L, 7L, 9, 1,
                101_000_000_000L, 5_000L, 102_000_000_000L, 0L, 0L, 0L, -1, 0L, 12, 0L, "Venue restarted", 0, 0L);
        codec.encode(in, buffer, 0);
        UnsafeBuffer v9 = new UnsafeBuffer(new byte[RfqEventCodec.MAX_LENGTH]);
        v9.putBytes(0, buffer, RfqEventCodec.PREFIX_LENGTH, RfqEventCodec.MAX_LENGTH - RfqEventCodec.PREFIX_LENGTH);

        assertThatThrownBy(() -> codec.decode(v9, 0)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("without a schema version");
        buffer.putByte(1, (byte) 18);
        assertThatThrownBy(() -> codec.decode(buffer, 0)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("schema version 18");
    }

    /// T-0309: `event` as read back from an entry written under `version`.
    static RfqEventCodec.Journaled versioned(final RfqEventCodec.Journaled event, final int version) {
        return new RfqEventCodec.Journaled(event.eventType(), event.targetSessionId(), event.status(),
                event.rfqId(), event.quoteId(), event.instrumentId(), event.side(), event.price(), event.quantity(),
                event.offerPrice(), event.bidSize(), event.offerSize(), event.expireTimeMs(), event.quoteType(),
                event.requestRef(), event.participantId(), event.tradeId(), event.text(), event.accountId(),
                event.transactTimeMs(), version);
    }
}
