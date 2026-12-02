/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.marketdata.sbe.v1.generated.IncrementalRefreshDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.MessageHeaderDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.SecurityState;
import com.soliscode.market.marketdata.sbe.v1.generated.SecurityStatusDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.Side;
import com.soliscode.market.marketdata.sbe.v1.generated.SnapshotFullRefreshDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.SystemEventCode;
import com.soliscode.market.marketdata.sbe.v1.generated.SystemEventDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.TradeMechanism;
import com.soliscode.market.marketdata.sbe.v1.generated.TradeReportDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.UpdateAction;
import com.soliscode.market.marketdata.spi.MdSbeSecurityState;
import com.soliscode.market.marketdata.spi.MdSbeSecurityStateEvent;
import com.soliscode.market.marketdata.spi.MdSbeSystemEvent;
import com.soliscode.market.marketdata.spi.MdSbeTrade;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import static org.assertj.core.api.Assertions.assertThat;

/// Encode→decode roundtrip tests for {@link SbeDefaultPlugin}. Each test
/// fires one event, captures the published bytes via
/// {@link InMemoryChannelBinding}, and decodes them with the SBE-generated
/// decoders to verify field-level fidelity. Also verifies channel seqNum
/// monotonicity (Rule WIR-4 / AC-6).
class SbeDefaultPluginTest {

    private static final int SCHEMA_ID = 200;
    /// Schema version 2 (ADR 046): prices are a `Price` composite, exponent −9.
    private static final int SCHEMA_VERSION = 4;

    private InMemoryChannelBinding channel;
    private SbeDefaultPlugin plugin;

    @BeforeEach
    void setUp() {
        channel = new InMemoryChannelBinding("live", MdSbeTransportKind.AERON_MULTICAST);
        plugin = new SbeDefaultPlugin(channel, SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES);
        plugin.start();
    }

    @Test
    @DisplayName("identity matches schema constants")
    void identityMatchesSchemaConstants() {
        assertThat(plugin.formatId()).isEqualTo("venue.default");
        assertThat(plugin.schemaVersion()).isEqualTo(SCHEMA_VERSION);
        assertThat(plugin.channels()).containsExactly(channel);
        assertThat(plugin.router().channelFor(42)).isEqualTo("live");
    }

    @Test
    @DisplayName("on book changed emits snapshot full refresh with correct fields")
    void onBookChangedEmitsSnapshotFullRefreshWithCorrectFields() {
        plugin.onBookChanged(new TestBookChanged(7L, 42,
                new long[]{100_000_000_000L, 99_000_000_000L}, new long[]{10, 20},
                new long[]{101_000_000_000L, 102_000_000_000L}, new long[]{15, 25}));

        DecodedHeader hdr = decodeHeader();
        assertThat(hdr.templateId).isEqualTo(SnapshotFullRefreshDecoder.TEMPLATE_ID);
        assertThat(hdr.schemaId).isEqualTo(SCHEMA_ID);
        assertThat(hdr.version).isEqualTo(SCHEMA_VERSION);

        SnapshotFullRefreshDecoder dec = new SnapshotFullRefreshDecoder();
        dec.wrap(hdr.buffer, MessageHeaderDecoder.ENCODED_LENGTH,
                hdr.blockLength, SCHEMA_VERSION);
        assertThat(dec.seqNum()).isEqualTo(1L);
        assertThat(dec.instrumentId()).isEqualTo(42);
        assertThat(dec.lastBookSeqNo()).isEqualTo(7L);
        assertThat(dec.state()).isEqualTo(SecurityState.TRADING);

        SnapshotFullRefreshDecoder.BidsDecoder bids = dec.bids();
        assertThat(bids.count()).isEqualTo(2);
        bids.next();
        assertThat(bids.level()).isEqualTo((short) 0);
        assertThat(bids.price().mantissa()).isEqualTo(100_000_000_000L);
        assertThat(bids.quantity()).isEqualTo(10L);
        bids.next();
        assertThat(bids.level()).isEqualTo((short) 1);
        assertThat(bids.price().mantissa()).isEqualTo(99_000_000_000L);

        SnapshotFullRefreshDecoder.AsksDecoder asks = dec.asks();
        assertThat(asks.count()).isEqualTo(2);
        asks.next();
        assertThat(asks.price().mantissa()).isEqualTo(101_000_000_000L);
        asks.next();
        assertThat(asks.price().mantissa()).isEqualTo(102_000_000_000L);
    }

    @Test
    @DisplayName("on book delta emits incremental refresh with correct fields")
    void onBookDeltaEmitsIncrementalRefreshWithCorrectFields() {
        plugin.onBookDelta(new TestBookDelta(11L, 42,
                new int[]{0, 1},               // side: BUY, SELL
                new int[]{0, 2},               // action: NEW, DELETE
                new long[]{100_000_000_000L, 101_000_000_000L},
                new long[]{10, 0}));

        DecodedHeader hdr = decodeHeader();
        assertThat(hdr.templateId).isEqualTo(IncrementalRefreshDecoder.TEMPLATE_ID);

        IncrementalRefreshDecoder dec = new IncrementalRefreshDecoder();
        dec.wrap(hdr.buffer, MessageHeaderDecoder.ENCODED_LENGTH,
                hdr.blockLength, SCHEMA_VERSION);
        assertThat(dec.seqNum()).isEqualTo(1L);
        assertThat(dec.instrumentId()).isEqualTo(42);
        assertThat(dec.bookSeqNo()).isEqualTo(11L);

        IncrementalRefreshDecoder.EntriesDecoder entries = dec.entries();
        assertThat(entries.count()).isEqualTo(2);
        entries.next();
        assertThat(entries.side()).isEqualTo(Side.BUY);
        assertThat(entries.action()).isEqualTo(UpdateAction.NEW);
        assertThat(entries.price().mantissa()).isEqualTo(100_000_000_000L);
        assertThat(entries.quantity()).isEqualTo(10L);
        entries.next();
        assertThat(entries.side()).isEqualTo(Side.SELL);
        assertThat(entries.action()).isEqualTo(UpdateAction.DELETE);
    }

    @Test
    @DisplayName("on trade emits trade report with correct fields")
    void onTradeEmitsTradeReportWithCorrectFields() {
        plugin.onTrade(new MdSbeTrade(42, 999L, 100_500_000_000L, 50L, true, 1_700_000_000L));

        DecodedHeader hdr = decodeHeader();
        assertThat(hdr.templateId).isEqualTo(TradeReportDecoder.TEMPLATE_ID);

        TradeReportDecoder dec = new TradeReportDecoder();
        dec.wrap(hdr.buffer, MessageHeaderDecoder.ENCODED_LENGTH,
                hdr.blockLength, SCHEMA_VERSION);
        assertThat(dec.seqNum()).isEqualTo(1L);
        assertThat(dec.instrumentId()).isEqualTo(42);
        assertThat(dec.tradeId()).isEqualTo(999L);
        assertThat(dec.price().mantissa()).isEqualTo(100_500_000_000L);
        assertThat(dec.price().exponent()).isEqualTo((byte) -9);
        assertThat(dec.quantity()).isEqualTo(50L);
        assertThat(dec.aggressorSide()).isEqualTo(Side.BUY);
        assertThat(dec.executionTime()).isEqualTo(1_700_000_000L);
        assertThat(dec.mechanism()).isEqualTo(TradeMechanism.ORDER_BOOK);
        assertThat(dec.tradeIncarnation()).as("T-0511: a trade with no log incarnation").isZero();
    }

    @Test
    @DisplayName("T-0511: a trade report carries the trade's log incarnation beside its id, 0 for none")
    void aTradeReportCarriesTheTradesLogIncarnation() {
        plugin.onTrade(new MdSbeTrade(42, 999L, 100_500_000_000L, 50L, true, 1_700_000_000L,
                MdSbeTrade.Mechanism.ORDER_BOOK, 0x1122_3344_5566_7788L));
        DecodedHeader hdr = decodeHeader();
        TradeReportDecoder dec = new TradeReportDecoder();
        dec.wrap(hdr.buffer, MessageHeaderDecoder.ENCODED_LENGTH, hdr.blockLength, hdr.version);
        assertThat(dec.tradeId()).isEqualTo(999L);
        assertThat(dec.tradeIncarnation()).isEqualTo(0x1122_3344_5566_7788L);
    }

    @Test
    @DisplayName("on trade rfq emits trade report with mechanism rfq at the end of the block")
    void onTradeRfqEmitsTradeReportWithMechanismRfqAtTheEndOfTheBlock() {
        // T-0307 (ADR 049 §8): schema version 3 appends `mechanism`; a version-2 decoder reads
        // the block up to it and skips it by blockLength.
        plugin.onTrade(new MdSbeTrade(42, 999L, 100_500_000_000L, 50L, false, 1_700_000_000L,
                MdSbeTrade.Mechanism.RFQ));

        DecodedHeader hdr = decodeHeader();
        assertThat(hdr.templateId).isEqualTo(TradeReportDecoder.TEMPLATE_ID);
        assertThat(hdr.version).isEqualTo(4);
        assertThat(hdr.blockLength).isEqualTo(TradeReportDecoder.BLOCK_LENGTH);
        // T-0511: schema version 4 appends `tradeIncarnation` (8 bytes) after `mechanism`.
        assertThat(TradeReportDecoder.mechanismEncodingOffset())
                .isEqualTo(TradeReportDecoder.BLOCK_LENGTH - 9);
        assertThat(TradeReportDecoder.tradeIncarnationEncodingOffset())
                .isEqualTo(TradeReportDecoder.BLOCK_LENGTH - 8);
        assertThat(TradeReportDecoder.tradeIncarnationSinceVersion()).isEqualTo(4);
        assertThat(TradeReportDecoder.mechanismSinceVersion()).isEqualTo(3);

        TradeReportDecoder dec = new TradeReportDecoder();
        dec.wrap(hdr.buffer, MessageHeaderDecoder.ENCODED_LENGTH, hdr.blockLength, SCHEMA_VERSION);
        assertThat(dec.tradeId()).isEqualTo(999L);
        assertThat(dec.aggressorSide()).isEqualTo(Side.SELL);
        assertThat(dec.mechanism()).isEqualTo(TradeMechanism.RFQ);

        // A version-2 reader of the same bytes sees the v2 fields and no mechanism.
        TradeReportDecoder v2 = new TradeReportDecoder();
        v2.wrap(hdr.buffer, MessageHeaderDecoder.ENCODED_LENGTH, hdr.blockLength, 2);
        assertThat(v2.tradeId()).isEqualTo(999L);
        assertThat(v2.executionTime()).isEqualTo(1_700_000_000L);
        assertThat(v2.mechanism()).isEqualTo(TradeMechanism.NULL_VAL);
    }

    @Test
    @DisplayName("on security state emits security status with correct fields")
    void onSecurityStateEmitsSecurityStatusWithCorrectFields() {
        plugin.onSecurityState(new MdSbeSecurityStateEvent(
                42, MdSbeSecurityState.HALTED, 7, 1_700_000_000L));

        DecodedHeader hdr = decodeHeader();
        assertThat(hdr.templateId).isEqualTo(SecurityStatusDecoder.TEMPLATE_ID);

        SecurityStatusDecoder dec = new SecurityStatusDecoder();
        dec.wrap(hdr.buffer, MessageHeaderDecoder.ENCODED_LENGTH,
                hdr.blockLength, SCHEMA_VERSION);
        assertThat(dec.seqNum()).isEqualTo(1L);
        assertThat(dec.instrumentId()).isEqualTo(42);
        assertThat(dec.state()).isEqualTo(SecurityState.HALTED);
        assertThat(dec.reasonCode()).isEqualTo(7);
    }

    @ParameterizedTest
    @EnumSource(MdSbeSecurityState.class)
    @DisplayName("every security state goes on the wire as the schema value of the same name")
    void everySecurityStateGoesOnTheWireAsTheSchemaValueOfTheSameName(final MdSbeSecurityState state) {
        plugin.onSecurityState(new MdSbeSecurityStateEvent(42, state, 0, 1L));

        DecodedHeader hdr = decodeHeader();
        SecurityStatusDecoder dec = new SecurityStatusDecoder();
        dec.wrap(hdr.buffer, MessageHeaderDecoder.ENCODED_LENGTH, hdr.blockLength, SCHEMA_VERSION);
        assertThat(dec.state()).isEqualTo(SecurityState.valueOf(state.name()));
    }

    @ParameterizedTest
    @CsvSource({
        "1, SESSION_START",
        "2, SESSION_END",
        "3, MARKET_OPEN",
        "4, MARKET_CLOSE",
        "5, MARKET_STATE_CHANGE",
        "99, SESSION_START"
    })
    @DisplayName("each system event code goes on the wire as its schema value and an unknown one as session start")
    void eachSystemEventCodeGoesOnTheWireAsItsSchemaValue(final int code, final SystemEventCode expected) {
        plugin.onSystemEvent(new MdSbeSystemEvent(code, 1L));

        DecodedHeader hdr = decodeHeader();
        SystemEventDecoder dec = new SystemEventDecoder();
        dec.wrap(hdr.buffer, MessageHeaderDecoder.ENCODED_LENGTH, hdr.blockLength, SCHEMA_VERSION);
        assertThat(dec.eventCode()).isEqualTo(expected);
    }

    @Test
    @DisplayName("on system event emits system event with correct fields")
    void onSystemEventEmitsSystemEventWithCorrectFields() {
        plugin.onSystemEvent(new MdSbeSystemEvent(
                MdSbeSystemEvent.CODE_MARKET_OPEN, 1_700_000_000L));

        DecodedHeader hdr = decodeHeader();
        assertThat(hdr.templateId).isEqualTo(SystemEventDecoder.TEMPLATE_ID);

        SystemEventDecoder dec = new SystemEventDecoder();
        dec.wrap(hdr.buffer, MessageHeaderDecoder.ENCODED_LENGTH,
                hdr.blockLength, SCHEMA_VERSION);
        assertThat(dec.seqNum()).isEqualTo(1L);
        assertThat(dec.eventCode()).isEqualTo(SystemEventCode.MARKET_OPEN);
    }

    @Test
    @DisplayName("channel seq num is dense and monotonic across mixed message types per rule WIR4")
    void channelSeqNumIsDenseAndMonotonicAcrossMixedMessageTypesPerRuleWIR4() {
        plugin.onBookChanged(new TestBookChanged(1, 42,
                new long[]{}, new long[]{}, new long[]{}, new long[]{}));
        plugin.onBookDelta(new TestBookDelta(2, 42,
                new int[]{0}, new int[]{0}, new long[]{100_000_000_000L}, new long[]{10}));
        plugin.onTrade(new MdSbeTrade(42, 1L, 100_000_000_000L, 5L, true, 0L));
        plugin.onSecurityState(new MdSbeSecurityStateEvent(
                42, MdSbeSecurityState.TRADING, 0, 0L));
        plugin.onSystemEvent(new MdSbeSystemEvent(MdSbeSystemEvent.CODE_SESSION_START, 0L));

        // Decode each captured publication's header + body and check seqNum
        long[] seqNums = new long[5];
        for (int i = 0; i < 5; i++) {
            DirectBuffer buf = new org.agrona.ExpandableArrayBuffer(channel.captured().get(i).length);
            ((MutableDirectBuffer) buf).putBytes(0, channel.captured().get(i));
            MessageHeaderDecoder hdr = new MessageHeaderDecoder();
            hdr.wrap(buf, 0);
            int tid = hdr.templateId();
            long seq;
            switch (tid) {
                case SnapshotFullRefreshDecoder.TEMPLATE_ID -> {
                    SnapshotFullRefreshDecoder d = new SnapshotFullRefreshDecoder();
                    d.wrap(buf, MessageHeaderDecoder.ENCODED_LENGTH,
                            hdr.blockLength(), SCHEMA_VERSION);
                    seq = d.seqNum();
                }
                case IncrementalRefreshDecoder.TEMPLATE_ID -> {
                    IncrementalRefreshDecoder d = new IncrementalRefreshDecoder();
                    d.wrap(buf, MessageHeaderDecoder.ENCODED_LENGTH,
                            hdr.blockLength(), SCHEMA_VERSION);
                    seq = d.seqNum();
                }
                case TradeReportDecoder.TEMPLATE_ID -> {
                    TradeReportDecoder d = new TradeReportDecoder();
                    d.wrap(buf, MessageHeaderDecoder.ENCODED_LENGTH,
                            hdr.blockLength(), SCHEMA_VERSION);
                    seq = d.seqNum();
                }
                case SecurityStatusDecoder.TEMPLATE_ID -> {
                    SecurityStatusDecoder d = new SecurityStatusDecoder();
                    d.wrap(buf, MessageHeaderDecoder.ENCODED_LENGTH,
                            hdr.blockLength(), SCHEMA_VERSION);
                    seq = d.seqNum();
                }
                case SystemEventDecoder.TEMPLATE_ID -> {
                    SystemEventDecoder d = new SystemEventDecoder();
                    d.wrap(buf, MessageHeaderDecoder.ENCODED_LENGTH,
                            hdr.blockLength(), SCHEMA_VERSION);
                    seq = d.seqNum();
                }
                default -> throw new AssertionError("Unknown templateId: " + tid);
            }
            seqNums[i] = seq;
        }
        assertThat(seqNums).containsExactly(1L, 2L, 3L, 4L, 5L);
    }

    // --- helpers --------------------------------------------------------

    private DecodedHeader decodeHeader() {
        assertThat(channel.captured()).hasSize(1);
        byte[] last = channel.captured().get(0);
        MutableDirectBuffer buf = new org.agrona.ExpandableArrayBuffer(last.length);
        buf.putBytes(0, last);
        MessageHeaderDecoder hdr = new MessageHeaderDecoder();
        hdr.wrap(buf, 0);
        return new DecodedHeader(buf, hdr.blockLength(), hdr.templateId(),
                hdr.schemaId(), hdr.version());
    }

    private record DecodedHeader(MutableDirectBuffer buffer,
                                  int blockLength,
                                  int templateId,
                                  int schemaId,
                                  int version) {}

    // --- BookChanged / BookDelta stubs ---------------------------------

    private record TestBookChanged(long seqNo, int instrumentId,
                                    long[] bidPrices, long[] bidQtys,
                                    long[] askPrices, long[] askQtys)
            implements BookChanged {
        @Override public long sequenceNumber() { return seqNo; }
        @Override public int bidLevelCount() { return bidPrices.length; }
        @Override public int askLevelCount() { return askPrices.length; }
        @Override public long bidPrice(final int level) { return bidPrices[level]; }
        @Override public long bidQuantity(final int level) { return bidQtys[level]; }
        @Override public long askPrice(final int level) { return askPrices[level]; }
        @Override public long askQuantity(final int level) { return askQtys[level]; }
    }

    private record TestBookDelta(long seqNo, int instrumentId,
                                  int[] sides, int[] actions,
                                  long[] prices, long[] qtys)
            implements BookDelta {
        @Override public long sequenceNumber() { return seqNo; }
        @Override public int entryCount() { return sides.length; }
        @Override public int side(final int entry) { return sides[entry]; }
        @Override public long price(final int entry) { return prices[entry]; }
        @Override public long quantity(final int entry) { return qtys[entry]; }
        @Override public int updateAction(final int entry) { return actions[entry]; }
        @Override public int orderCount(final int entry) { return 0; }
    }
}
