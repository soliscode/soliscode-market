package com.soliscode.market.eod;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class CsvSettlementFormatTest {

    private static final LocalDate BDATE = LocalDate.of(2025, 1, 15);
    private static final LocalDate SDATE = LocalDate.of(2025, 1, 17);

    private final CsvSettlementFormat format = new CsvSettlementFormat();

    @Test
    void should_returnCsvFileExtension() {
        assertThat(format.fileExtension()).isEqualTo("csv");
    }

    @Test
    void should_writeHeaderLine() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        format.write(List.of(), out);
        String output = out.toString();
        assertThat(output).startsWith("businessDate,accountId,instrumentId,symbol,");
        assertThat(output).contains("longQty,shortQty,netQty,grossTraded,settledFillCount,settlementDate");
    }

    @Test
    void should_writeOneRecord() throws IOException {
        SettlementRecord record = new SettlementRecord(
            BDATE, 1, 2, "AAPL", 100L, 40L, 60L, 140L, 3, SDATE);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        format.write(List.of(record), out);
        String output = out.toString();
        String[] lines = output.split("\n");
        assertThat(lines).hasSize(2); // header + 1 data row
        assertThat(lines[1]).contains("AAPL");
        assertThat(lines[1]).contains("100");
        assertThat(lines[1]).contains("40");
        assertThat(lines[1]).contains("60");
    }

    @Test
    void should_writeMultipleRecords() throws IOException {
        SettlementRecord r1 = new SettlementRecord(BDATE, 1, 1, "AAPL", 100L, 0L, 100L, 100L, 1, SDATE);
        SettlementRecord r2 = new SettlementRecord(BDATE, 2, 2, "MSFT", 50L, 20L, 30L, 70L, 2, SDATE);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        format.write(List.of(r1, r2), out);
        String[] lines = out.toString().split("\n");
        assertThat(lines).hasSize(3);
    }

    @Test
    void should_includeBusinessDateAndSettlementDate() throws IOException {
        SettlementRecord record = new SettlementRecord(BDATE, 1, 1, "AAPL", 100L, 0L, 100L, 100L, 1, SDATE);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        format.write(List.of(record), out);
        String output = out.toString();
        assertThat(output).contains("2025-01-15");
        assertThat(output).contains("2025-01-17");
    }

    @Test
    void should_writeHeaderOnly_whenNoRecords() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        format.write(List.of(), out);
        String[] lines = out.toString().trim().split("\n");
        assertThat(lines).hasSize(1);
    }
}
