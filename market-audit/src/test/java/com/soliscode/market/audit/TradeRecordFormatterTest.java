package com.soliscode.market.audit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.PriceScale;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class TradeRecordFormatterTest {

    private TradeRecord sample() {
        return new TradeRecord(42L, 1, 0, PriceScale.UNIT, 100L, 100L, 0L, 999_000_000L);
    }

    @Test
    void should_formatCsv_withAllFields() {
        TradeRecordFormatter fmt = new TradeRecordFormatter(TradeRecordFormatter.Format.CSV);
        CharSequence result = fmt.format(sample());
        assertThat(result.toString()).isEqualTo("42,1,0,1,100,100,0,999000000");
    }

    @Test
    void should_formatJson_withAllFields() {
        TradeRecordFormatter fmt = new TradeRecordFormatter(TradeRecordFormatter.Format.JSON);
        CharSequence result = fmt.format(sample());
        String json = result.toString();
        assertThat(json).startsWith("{");
        assertThat(json).endsWith("}");
        assertThat(json).contains("\"orderId\":42");
        assertThat(json).contains("\"fillPrice\":\"1\"");
        assertThat(json).contains("\"timestampNanos\":999000000");
    }

    @Test
    void should_reuseBuffer_acrossFormats() {
        TradeRecordFormatter fmt = new TradeRecordFormatter(TradeRecordFormatter.Format.CSV);
        CharSequence first = fmt.format(sample());
        String firstStr = first.toString();
        CharSequence second = fmt.format(
                new TradeRecord(99L, 2, 1, 2 * PriceScale.UNIT, 50L, 50L, 0L, 0L));
        // Buffer should be reused — first reference now stale
        assertThat(second.toString()).isNotEqualTo(firstStr);
    }

    @Test
    void should_formatCsv_withZeroFields() {
        TradeRecord zero = new TradeRecord(0L, 0, 0, 0L, 0L, 0L, 0L, 0L);
        TradeRecordFormatter fmt = new TradeRecordFormatter(TradeRecordFormatter.Format.CSV);
        assertThat(fmt.format(zero).toString()).isEqualTo("0,0,0,0,0,0,0,0");
    }

    @Test
    void should_formatJson_validStructure() {
        TradeRecordFormatter fmt = new TradeRecordFormatter(TradeRecordFormatter.Format.JSON);
        String json = fmt.format(sample()).toString();
        assertThat(json).contains("\"instrumentId\":1");
        assertThat(json).contains("\"side\":0");
        assertThat(json).contains("\"fillQuantity\":100");
    }

    @Test
    void should_formatCsv_sellSide() {
        TradeRecord sell = new TradeRecord(1L, 1, 1, PriceScale.UNIT, 100L, 100L, 0L, 0L);
        TradeRecordFormatter fmt = new TradeRecordFormatter(TradeRecordFormatter.Format.CSV);
        assertThat(fmt.format(sell).toString()).contains(",1,1,");
    }

    @Test
    void should_formatJson_withLargeValues() {
        TradeRecord big = new TradeRecord(Long.MAX_VALUE, Integer.MAX_VALUE, 1,
                Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE);
        TradeRecordFormatter fmt = new TradeRecordFormatter(TradeRecordFormatter.Format.JSON);
        String json = fmt.format(big).toString();
        assertThat(json).contains(String.valueOf(Long.MAX_VALUE));
    }

    @Test
    void should_formatCsv_noTrailingDelimiter() {
        TradeRecordFormatter fmt = new TradeRecordFormatter(TradeRecordFormatter.Format.CSV);
        String csv = fmt.format(sample()).toString();
        assertThat(csv).doesNotEndWith(",");
    }

    @Test
    void should_writeBinaryFractionPrices_exactly_inCsvAndJson() {
        // 99.515625 = 99 + 33/64 and 0.00390625 = 1/256: exact at 10^9, not at 10^4.
        TradeRecord a = new TradeRecord(1L, 1, 0, 99_515_625_000L, 10L, 10L, 0L, 0L);
        TradeRecord b = new TradeRecord(2L, 1, 1, 3_906_250L, 10L, 10L, 0L, 0L);
        TradeRecordFormatter csv = new TradeRecordFormatter(TradeRecordFormatter.Format.CSV);
        assertThat(csv.format(a).toString()).isEqualTo("1,1,0,99.515625,10,10,0,0");
        assertThat(csv.format(b).toString()).isEqualTo("2,1,1,0.00390625,10,10,0,0");
        TradeRecordFormatter json = new TradeRecordFormatter(TradeRecordFormatter.Format.JSON);
        assertThat(json.format(a).toString()).contains("\"fillPrice\":\"99.515625\"");
        assertThat(json.format(b).toString()).contains("\"fillPrice\":\"0.00390625\"");
    }
}
