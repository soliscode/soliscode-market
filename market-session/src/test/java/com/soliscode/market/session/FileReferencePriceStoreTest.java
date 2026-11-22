/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static com.soliscode.market.session.FileReferencePriceStore.HEADER;
import static org.assertj.core.api.Assertions.assertThat;

/// FileReferencePriceStore: loadInto from CSV, persist, missing file no-op, corrupt line skipped.
@Tag("unit")
class FileReferencePriceStoreTest {

    private Path tempDir;
    private String csvPath;

    @BeforeEach
    void setUp() throws IOException {
        tempDir = Files.createTempDirectory("ref-price-test");
        csvPath = tempDir.resolve("reference-prices.csv").toString();
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.walk(tempDir)
                .sorted(Comparator.reverseOrder())
                .forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (final IOException ignored) {
                        // intentionally empty
                    }
                });
    }

    @Test
    @DisplayName("should load into from csv")
    void shouldLoadIntoFromCsv() throws IOException {
        Files.writeString(Path.of(csvPath),
                HEADER + "\n" + "1,100000,0,0,1000\n2,200000,50000,1,2000\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.loadInto(cache);

        assertThat(cache.getLastPrice(1)).isEqualTo(100000L);
        assertThat(cache.getLastPrice(2)).isEqualTo(200000L);
    }

    @Test
    @DisplayName("should skip corrupt line")
    void shouldSkipCorruptLine() throws IOException {
        Files.writeString(Path.of(csvPath),
                HEADER + "\n" + "1,100000,0,0,1000\nBADLINE\n2,200000,50000,1,2000\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.loadInto(cache);

        assertThat(cache.getLastPrice(1)).isEqualTo(100000L);
        assertThat(cache.getLastPrice(2)).isEqualTo(200000L);
    }

    @Test
    @DisplayName("should no op when file does not exist")
    void shouldNoOpWhenFileDoesNotExist() {
        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(
                tempDir.resolve("nonexistent.csv").toString());
        store.loadInto(cache);
        assertThat(cache.size()).isEqualTo(0);
    }

    @Test
    @DisplayName("should skip comment lines")
    void shouldSkipCommentLines() throws IOException {
        Files.writeString(Path.of(csvPath),
                HEADER + "\n" + "# Header comment\n1,100000,0,0,1000\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.loadInto(cache);

        assertThat(cache.getLastPrice(1)).isEqualTo(100000L);
    }

    @Test
    @DisplayName("should skip empty lines")
    void shouldSkipEmptyLines() throws IOException {
        Files.writeString(Path.of(csvPath),
                HEADER + "\n" + "\n1,100000,0,0,1000\n\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.loadInto(cache);

        assertThat(cache.getLastPrice(1)).isEqualTo(100000L);
    }

    @Test
    @DisplayName("should persist entry to csv")
    void shouldPersistEntryToCsv() throws IOException {
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.persistEntry(1, 100000L, 0L, 0, System.currentTimeMillis());

        String content = Files.readString(Path.of(csvPath));
        assertThat(content).startsWith(HEADER + "\n").contains("1,100000,0,0,");
    }

    /// T-0290 (ADR 046): a file written before the header is at 4 decimals; its prices are
    /// multiplied by 10^5 and the file is rewritten at the new scale, once.
    @Test
    @DisplayName("a file without the header is converted to nine decimals and rewritten")
    void aFileWithoutTheHeaderIsConvertedToNineDecimalsAndRewritten() throws IOException {
        Files.writeString(Path.of(csvPath), "# written by 0.1.23\n1,995156,0,0,1000\n2,0,1000000,1,2000\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        new FileReferencePriceStore(csvPath).loadInto(cache);
        assertThat(cache.getLastPrice(1)).as("99.5156").isEqualTo(99_515_600_000L);
        assertThat(cache.getLastPrice(2)).as("100").isEqualTo(100_000_000_000L);
        assertThat(Files.readAllLines(Path.of(csvPath)))
                .containsExactly(HEADER, "1,99515600000,0,0,1000", "2,0,100000000000,1,2000");

        LastTradePriceCache again = new LastTradePriceCache(16);
        new FileReferencePriceStore(csvPath).loadInto(again);
        assertThat(again.getLastPrice(1)).as("not converted twice").isEqualTo(99_515_600_000L);
    }

    @Test
    @DisplayName("an old price too large for the new scale is skipped not wrapped")
    void anOldPriceTooLargeForTheNewScaleIsSkippedNotWrapped() throws IOException {
        Files.writeString(Path.of(csvPath), "1,9000000000000000,0,0,1000\n2,10000,0,0,1000\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        new FileReferencePriceStore(csvPath).loadInto(cache);
        assertThat(cache.getLastPrice(1)).isZero();
        assertThat(cache.getLastPrice(2)).as("1.00").isEqualTo(1_000_000_000L);
    }

    @Test
    @DisplayName("should load seed data correctly")
    void shouldLoadSeedDataCorrectly() throws IOException {
        Files.writeString(Path.of(csvPath),
                HEADER + "\n" + "1,0,80000,1,3000\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.loadInto(cache);

        // Seeded with clobLastPx=0, rfqLastPx=80000
        assertThat(cache.getLastPrice(1)).isEqualTo(80000L);
    }
}
