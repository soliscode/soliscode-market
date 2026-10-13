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
        assertThat(lines).hasSize(3); // header + 1 data row + trailer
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
        assertThat(lines).hasSize(4);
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

    /// T-0252 (Rule EOD-6): a file with no data rows still ends with its trailer, both counts 0.
    @Test
    void should_writeHeaderAndAZeroTrailer_whenNoRecords() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        format.write(List.of(), out);
        String[] lines = out.toString().split("\n");
        assertThat(lines).hasSize(2);
        assertThat(lines[1]).isEqualTo("TRAILER,RecordCount=0,ControlSum=0");
    }

    /// T-0252 (Rule EOD-6): the trailer follows the data rows; `ControlSum` is the sum of the
    /// absolute net quantities, so a short position adds to it.
    @Test
    void should_endWithATrailer_countingTheRowsAndSummingAbsoluteNetQuantities() throws IOException {
        SettlementRecord flat = new SettlementRecord(BDATE, 1, 1, "AAPL", 50L, 50L, 0L, 100L, 2, SDATE);
        SettlementRecord isLong = new SettlementRecord(BDATE, 1, 2, "MSFT", 100L, 40L, 60L, 140L, 3, SDATE);
        SettlementRecord isShort = new SettlementRecord(BDATE, 2, 2, "MSFT", 40L, 100L, -60L, 140L, 3, SDATE);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        format.write(List.of(flat, isLong, isShort), out);

        String output = out.toString();
        String[] lines = output.split("\n");
        assertThat(lines).hasSize(5);
        assertThat(lines[4]).isEqualTo("TRAILER,RecordCount=3,ControlSum=120");
        assertThat(output).as("the trailer line is terminated").endsWith("ControlSum=120\n");
    }
}
