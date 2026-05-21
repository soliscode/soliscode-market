package com.soliscode.market.session;

import java.util.Objects;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for Feature 025 (Peg Orders) — ExecutionReportBuilder peg-tag echo.
///
/// Verifies that FIX tags 1094 (PegPriceType), 211 (PegOffsetValue), and 1096 (PegLimitPrice)
/// are set or omitted in the ExecutionReport according to the peg fields on the OrderContext.
@Tag("unit")
class PegExecutionReportEchoTest {

    private static final int TAG_PEG_PRICE_TYPE  = 1094;
    private static final int TAG_PEG_OFFSET      = 211;
    private static final int TAG_PEG_LIMIT_PRICE = 1096;

    private ExecutionReportBuilder builder;
    private long seqNo = 1L;

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 100, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        builder = new ExecutionReportBuilder(
                new ExecIdGenerator(0),
                new DuplicateEventFilter(2),
                instrumentService,
                new LastTradePriceCache(16));
    }

    // Builds a NEW execution event; seqNo is auto-incremented to avoid dedup rejections.
    private MatchingEvent newEvent() {
        long sn = seqNo++;
        return new MatchingEvent() {
            @Override public int eventType()              { return 1; }
            @Override public long orderId()               { return (1L << 48) | 1L; }
            @Override public int execType()               { return ExecType.NEW.wireValue(); }
            @Override public long fillPrice()             { return 0L; }
            @Override public long fillQuantity()          { return 0L; }
            @Override public long leavesQuantity()        { return 100L; }
            @Override public long cumulativeQuantity()    { return 0L; }
            @Override public long eventSeqNo()            { return sn; }
            @Override public long receiptTimestampNs()    { return 0L; }
            @Override public long executionTimestampNs()  { return 0L; }
            @Override public String clOrdId()             { return "ORD-001"; }
        };
    }

    private MutableOrderContext makeCtx(final int side, final byte pegType, final int pegOffset,
                                        final long pegLimitPrice) {
        OrderContext immutable = new OrderContext(
                (1L << 48) | 1L, "ORD-001", 1, 1,
                side, 0, 0,
                10_000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L,
                pegType, pegOffset, pegLimitPrice, 0);
        return new MutableOrderContext(immutable, "AAPL", "ACCT1");
    }

    // --- NONE: no peg tags emitted ---

    @Test
    void should_omitPegTags_when_pegTypeNone() {
        MutableOrderContext ctx = makeCtx(0, PegType.NONE.wireValue(), 0, 0L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.isSetField(TAG_PEG_PRICE_TYPE)).isFalse();
        assertThat(er.isSetField(TAG_PEG_OFFSET)).isFalse();
        assertThat(er.isSetField(TAG_PEG_LIMIT_PRICE)).isFalse();
    }

    // --- BID_PEG (side=0): tag 1094 = "5", 211/1096 absent when offset=0 and limitPrice=0 ---

    @Test
    void should_emitPegPriceType5_for_BID_PEG_buySide() throws Exception {
        MutableOrderContext ctx = makeCtx(0, PegType.BID_PEG.wireValue(), 0, 0L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.isSetField(TAG_PEG_PRICE_TYPE)).isTrue();
        assertThat(er.getString(TAG_PEG_PRICE_TYPE)).isEqualTo("5");
        assertThat(er.isSetField(TAG_PEG_OFFSET)).isFalse();
        assertThat(er.isSetField(TAG_PEG_LIMIT_PRICE)).isFalse();
    }

    // --- ASK_PEG (side=1): tag 1094 = "4" ---

    @Test
    void should_emitPegPriceType4_for_ASK_PEG_sellSide() throws Exception {
        MutableOrderContext ctx = makeCtx(1, PegType.ASK_PEG.wireValue(), 0, 0L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.isSetField(TAG_PEG_PRICE_TYPE)).isTrue();
        assertThat(er.getString(TAG_PEG_PRICE_TYPE)).isEqualTo("4");
    }

    // --- MID_PEG: tag 1094 = "2" ---

    @Test
    void should_emitPegPriceType2_for_MID_PEG() throws Exception {
        MutableOrderContext ctx = makeCtx(0, PegType.MID_PEG.wireValue(), 0, 0L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.isSetField(TAG_PEG_PRICE_TYPE)).isTrue();
        assertThat(er.getString(TAG_PEG_PRICE_TYPE)).isEqualTo("2");
    }

    // --- MARKET_PEG buy (side=0): tag 1094 = "4" ---

    @Test
    void should_emitPegPriceType4_for_MARKET_PEG_buySide() throws Exception {
        MutableOrderContext ctx = makeCtx(0, PegType.MARKET_PEG.wireValue(), 0, 0L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.isSetField(TAG_PEG_PRICE_TYPE)).isTrue();
        assertThat(er.getString(TAG_PEG_PRICE_TYPE)).isEqualTo("4");
    }

    // --- MARKET_PEG sell (side=1): tag 1094 = "5" ---

    @Test
    void should_emitPegPriceType5_for_MARKET_PEG_sellSide() throws Exception {
        MutableOrderContext ctx = makeCtx(1, PegType.MARKET_PEG.wireValue(), 0, 0L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.isSetField(TAG_PEG_PRICE_TYPE)).isTrue();
        assertThat(er.getString(TAG_PEG_PRICE_TYPE)).isEqualTo("5");
    }

    // --- Non-zero pegOffset: tag 211 is set ---

    @Test
    void should_emitPegOffset_when_nonZero() throws Exception {
        MutableOrderContext ctx = makeCtx(0, PegType.BID_PEG.wireValue(), -1, 0L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.isSetField(TAG_PEG_OFFSET)).isTrue();
        assertThat(er.getString(TAG_PEG_OFFSET)).isEqualTo("-1");
    }

    // --- Zero pegOffset: tag 211 is absent ---

    @Test
    void should_omitPegOffset_when_zero() {
        MutableOrderContext ctx = makeCtx(0, PegType.BID_PEG.wireValue(), 0, 0L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.isSetField(TAG_PEG_OFFSET)).isFalse();
    }

    // --- Non-zero pegLimitPrice: tag 1096 is set (as double / 10_000) ---

    @Test
    void should_emitPegLimitPrice_when_nonZero() throws Exception {
        // 15_000 fixed-point → 1.5 double
        MutableOrderContext ctx = makeCtx(0, PegType.BID_PEG.wireValue(), 0, 15_000L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.isSetField(TAG_PEG_LIMIT_PRICE)).isTrue();
        assertThat(er.getDouble(TAG_PEG_LIMIT_PRICE)).isCloseTo(1.5, Offset.offset(0.0001));
    }

    // --- Zero pegLimitPrice: tag 1096 is absent ---

    @Test
    void should_omitPegLimitPrice_when_zero() {
        MutableOrderContext ctx = makeCtx(0, PegType.BID_PEG.wireValue(), 0, 0L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.isSetField(TAG_PEG_LIMIT_PRICE)).isFalse();
    }

    // --- All three peg fields set together ---

    @Test
    void should_emitAllPegTags_when_allFieldsNonZero() throws Exception {
        MutableOrderContext ctx = makeCtx(0, PegType.BID_PEG.wireValue(), 2, 20_000L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.getString(TAG_PEG_PRICE_TYPE)).isEqualTo("5");
        assertThat(er.getString(TAG_PEG_OFFSET)).isEqualTo("2");
        assertThat(er.getDouble(TAG_PEG_LIMIT_PRICE)).isCloseTo(2.0, Offset.offset(0.0001));
    }

    // --- Cancel/replace peg param override ---

    /// After updatePegParams() is called (simulating a cancel/replace that sent new peg tags),
    /// the echoed tags must reflect the new params, not the original immutable OrderContext values.
    @Test
    void should_echoUpdatedPegType_after_updatePegParams() throws Exception {
        // Original: BID_PEG buy, no offset, no cap
        MutableOrderContext ctx = makeCtx(0, PegType.BID_PEG.wireValue(), 0, 0L);
        // Cancel/replace changes to MID_PEG with offset=2 and cap=2.0
        ctx.updatePegParams(PegType.MID_PEG.wireValue(), 2, 20_000L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.getString(TAG_PEG_PRICE_TYPE)).isEqualTo("2"); // MID_PEG → 2
        assertThat(er.getString(TAG_PEG_OFFSET)).isEqualTo("2");
        assertThat(er.getDouble(TAG_PEG_LIMIT_PRICE)).isCloseTo(2.0, Offset.offset(0.0001));
    }

    /// updatePegParams() with the same peg type but a new offset should echo the new offset.
    @Test
    void should_echoUpdatedOffset_when_pegTypePreserved_after_updatePegParams() throws Exception {
        // Original: BID_PEG buy, no offset
        MutableOrderContext ctx = makeCtx(0, PegType.BID_PEG.wireValue(), 0, 0L);
        // Cancel/replace preserves BID_PEG but adds offset=3
        ctx.updatePegParams(PegType.BID_PEG.wireValue(), 3, 0L);
        Message er = Objects.requireNonNull(builder.build(newEvent(), ctx, 0));

        assertThat(er).isNotNull();
        assertThat(er.getString(TAG_PEG_PRICE_TYPE)).isEqualTo("5"); // BID_PEG buy → 5
        assertThat(er.getString(TAG_PEG_OFFSET)).isEqualTo("3");
        assertThat(er.isSetField(TAG_PEG_LIMIT_PRICE)).isFalse();
    }
}
