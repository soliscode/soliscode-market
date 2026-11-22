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

import com.soliscode.market.api.RfqBestExecutionEvent;
import com.soliscode.market.api.RfqBestExecutionView;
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

        assertThat(length).isEqualTo(RfqCommandCodec.length(3));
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
                new RfqCommandCodec.Line(13L, 0, 0, 0L, 0L, 0, 0, List.of(), 0));
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(6, 0x10000001, 0, 0, 0, 10L, 0L, 0, 0L, 0L, 0L, 0L,
                0L, 0L, 0, 0L, 3, 0L, 0L, 0, List.of(), 0, lines);

        int length = codec.encode(in, 6L, 1_700_000_000_000L, buffer, 0);

        assertThat(codec.decode(buffer, 0, length).lines()).extracting(RfqCommandCodec.Line::rfqId)
                .containsExactly(11L, 13L);
        assertThat(codec.decode(buffer, 0, length).lineNumber(1)).as("T-0379: 0 written reads as index + 1")
                .isEqualTo(2);
    }

    /// T-0355: a single request's entry carries no lines group, as version 11 wrote it, and reads as
    /// no lines; an entry of version 10 or 11 is read the same way.
    @Test
    @DisplayName("a single request entry has no lines group and reads as no lines")
    void aSingleRequestEntryHasNoLinesGroupAndReadsAsNoLines() {
        RfqCommandCodec codec = new RfqCommandCodec();
        RfqCommandCodec.Logged in = new RfqCommandCodec.Logged(1, 3, 0, 0, 1, 42L, 0L, 9, 0L, 0L, 0L, 0L,
                1_000L, 0L, 0, 0L, 12, 0L, 0L, 7, List.of(2), 0);

        int length = codec.encode(in, 5L, 1_700_000_000_000L, buffer, 8);
        RfqCommandCodec.Logged out = codec.decode(buffer, 8, length);

        assertThat(length).as("as version 11 wrote it").isEqualTo(RfqCommandCodec.length(1));
        assertThat(out.lineCount()).isZero();
        assertThat(out.namedDealers()).containsExactly(2);
    }

    /// T-0355: an event's group fields round-trip; an entry written under version 11 (whose padding
    /// they now use) reads them as 0.
    @Test
    @DisplayName("an events group fields round trip and a version 11 entry reads them as 0")
    void anEventsGroupFieldsRoundTripAndAVersion11EntryReadsThemAs0() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.INVITATION, 0x10000001, 0, 11L, 0L, 9,
                0, 0L, 100L, 0L, 0L, 0L, 1_700_000_000_123L, 1, 0L, 4, 0L, "", 0, 0L, RfqEventCodec.SCHEMA_VERSION,
                2, 5);

        codec.encode(in, buffer, 0);
        RfqEvent out = codec.decode(buffer, 0);

        assertThat(out.groupIndex()).isEqualTo(2);
        assertThat(out.groupSize()).isEqualTo(5);
        assertThat(out).isEqualTo(in);

        buffer.putByte(1, (byte) 11);
        RfqEvent old = codec.decode(buffer, 0);
        assertThat(old.schemaVersion()).isEqualTo(11);
        assertThat(old.groupIndex()).isZero();
        assertThat(old.groupSize()).isZero();
        assertThat(old.rfqId()).isEqualTo(11L);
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

    /// T-0313: an entry of schema 10 to 12 has the 112-byte block and its text right after it; it
    /// reads whole, naming no one.
    @Test
    @DisplayName("a version 12 entry with text reads whole and names no one")
    void aVersion12EntryWithTextReadsWholeAndNamesNoOne() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.RFQ_ENDED, 5, 7, 11L, 0L, 9,
                0, 0L, 0L, 0L, 0L, 0L, 0L, -1, 0L, 4, 0L, "Quote window closed", 0, 1_700_000_000_000L,
                RfqEventCodec.SCHEMA_VERSION, 2, 3, 12);

        for (int version = 10; version <= 12; version++) {
            RfqEvent old = codec.decode(version12Entry(codec, in, version), 0);
            assertThat(old.schemaVersion()).isEqualTo(version);
            assertThat(old.text()).isEqualTo("Quote window closed");
            assertThat(old.transactTimeMs()).isEqualTo(1_700_000_000_000L);
            assertThat(old.participantId()).isEqualTo(4);
            assertThat(old.counterpartyId()).isZero();
        }
    }

    /// T-0313: a best-execution entry of schema 12 reads its record from after the 112-byte block.
    @Test
    @DisplayName("a version 12 best execution entry reads its record")
    void aVersion12BestExecutionEntryReadsItsRecord() {
        RfqEventCodec codec = new RfqEventCodec();
        BestExecutionFixtures.MutableView view = new BestExecutionFixtures.MutableView(
                BestExecutionFixtures.record(3L, 2, 2, "first"));

        RfqEvent old = codec.decode(version12Entry(codec, new BestExecutionFixtures.ReusedEvent(view), 12), 0);

        RfqBestExecutionView record = ((RfqBestExecutionEvent) old).record();
        assertThat(record.rfqId()).isEqualTo(3L);
        assertThat(record.endText()).isEqualTo("first");
        // T-0312: the record's bytes at offset 150 hold the fixture's SELL; a version 12 entry has no trade side.
        assertThat(view.tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_SELL);
        assertThat(record.tradeSide()).isEqualTo(RfqBestExecutionView.TRADE_SIDE_NONE);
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

        assertThat(RfqEventCodec.SCHEMA_VERSION).isGreaterThanOrEqualTo(RfqEventCodec.COUNTER_PRICE_VERSION);
        assertThat(out.counterPrice()).isEqualTo(100L);
        assertThat(out).isEqualTo(in);
    }

    /// T-0357: an entry of schema 13 has the 120-byte block and its text right after it; it reads whole,
    /// its counterparty kept and no counter's price.
    @Test
    @DisplayName("a version 13 entry with text reads whole with no counter price")
    void aVersion13EntryWithTextReadsWholeWithNoCounterPrice() {
        RfqEventCodec codec = new RfqEventCodec();
        RfqEventCodec.Journaled in = new RfqEventCodec.Journaled(RfqEvent.STATUS_REPORT, 5, 0, 11L, 3L, 9,
                0, 0L, 0L, 0L, 0L, 0L, 0L, -1, 0L, 4, 0L, "Quote window closed", 0, 1_700_000_000_000L,
                RfqEventCodec.SCHEMA_VERSION, 0, 0, 12, 100L);

        RfqEvent old = codec.decode(olderEntry(codec, in, 13, RfqEventCodec.VERSION_13_BLOCK_LENGTH), 0);

        assertThat(old.schemaVersion()).isEqualTo(13);
        assertThat(old.text()).isEqualTo("Quote window closed");
        assertThat(old.counterpartyId()).isEqualTo(12);
        assertThat(old.counterPrice()).isZero();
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

    /// T-0312 (RQ-12): a hit's side round-trips; an entry written before reads its zeroed padding as none.
    @Test
    @DisplayName("a responses side round trips and an entry without one reads none")
    void aResponsesSideRoundTripsAndAnEntryWithoutOneReadsNone() {
        RfqCommandCodec codec = new RfqCommandCodec();
        RfqCommandCodec.Logged hit = new RfqCommandCodec.Logged(4, 3, 0, 0, 0xFF, 42L, 77L, 9, 0L, 0L, 0L, 0L,
                0L, 0L, 0, 88L, 12, 0L, 0L, 0, List.of(), 0, List.of(), RfqCommand.RESPONSE_SIDE_SELL);
        int length = codec.encode(hit, 6L, 1_700_000_000_000L, buffer, 8);
        assertThat(codec.decode(buffer, 8, length).responseSide()).isEqualTo(RfqCommand.RESPONSE_SIDE_SELL);

        // An entry of versions 10 to 14 has zeros at offset 116, where nothing was ever written.
        buffer.putByte(8 + 116, (byte) 0);
        assertThat(codec.decode(buffer, 8, length).responseSide()).isEqualTo(RfqCommand.RESPONSE_SIDE_NONE);
        // A byte that is no side reads as none.
        buffer.putByte(8 + 116, (byte) 7);
        assertThat(codec.decode(buffer, 8, length).responseSide()).isEqualTo(RfqCommand.RESPONSE_SIDE_NONE);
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
        assertThat(out.responseSide()).as("T-0312: not in a version 9 block").isZero();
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

    /// T-0313: the entry a release of schema `version` (10 to 12) wrote for `event`: the marker and
    /// `version`, the 112-byte block of those versions, then the text; a best-execution body after
    /// the text is kept.
    ///
    /// @param codec the codec
    /// @param event the event
    /// @param version the schema version, 10 to 12
    /// @return the entry
    static UnsafeBuffer version12Entry(final RfqEventCodec codec, final RfqEvent event, final int version) {
        return olderEntry(codec, event, version, RfqEventCodec.VERSION_10_BLOCK_LENGTH);
    }

    /// T-0357: `event` as an entry of schema `version` whose block is `blockLength` bytes: the current
    /// block cut to it, then the text (or a best-execution body) right after.
    static UnsafeBuffer olderEntry(final RfqEventCodec codec, final RfqEvent event, final int version,
                                   final int blockLength) {
        UnsafeBuffer encoded = new UnsafeBuffer(new byte[RfqEventCodec.MAX_LENGTH]);
        int length = codec.encode(event, encoded, 0);
        int block = RfqEventCodec.PREFIX_LENGTH;
        int text = block + com.soliscode.market.transport.codec.sbe.generated.RfqEventEncoder.BLOCK_LENGTH;
        int rest = length - text;
        UnsafeBuffer old = new UnsafeBuffer(new byte[block + blockLength + rest]);
        old.putByte(0, (byte) RfqEventCodec.MARKER);
        old.putByte(1, (byte) version);
        old.putBytes(block, encoded, block, blockLength);
        old.putBytes(block + blockLength, encoded, text, rest);
        return old;
    }
}
