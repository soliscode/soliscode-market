package com.soliscode.market.session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
                    } catch (IOException ignored) {
                        // intentionally empty
                    }
                });
    }

    @Test
    void should_loadInto_from_csv() throws IOException {
        Files.writeString(Path.of(csvPath),
                "1,100000,0,0,1000\n2,200000,50000,1,2000\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.loadInto(cache);

        assertThat(cache.getLastPrice(1)).isEqualTo(100000L);
        assertThat(cache.getLastPrice(2)).isEqualTo(200000L);
    }

    @Test
    void should_skipCorruptLine() throws IOException {
        Files.writeString(Path.of(csvPath),
                "1,100000,0,0,1000\nBADLINE\n2,200000,50000,1,2000\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.loadInto(cache);

        assertThat(cache.getLastPrice(1)).isEqualTo(100000L);
        assertThat(cache.getLastPrice(2)).isEqualTo(200000L);
    }

    @Test
    void should_noOp_when_fileDoesNotExist() {
        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(
                tempDir.resolve("nonexistent.csv").toString());
        store.loadInto(cache);
        assertThat(cache.size()).isEqualTo(0);
    }

    @Test
    void should_skipCommentLines() throws IOException {
        Files.writeString(Path.of(csvPath),
                "# Header comment\n1,100000,0,0,1000\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.loadInto(cache);

        assertThat(cache.getLastPrice(1)).isEqualTo(100000L);
    }

    @Test
    void should_skipEmptyLines() throws IOException {
        Files.writeString(Path.of(csvPath),
                "\n1,100000,0,0,1000\n\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.loadInto(cache);

        assertThat(cache.getLastPrice(1)).isEqualTo(100000L);
    }

    @Test
    void should_persistEntry_to_csv() throws IOException {
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.persistEntry(1, 100000L, 0L, 0, System.currentTimeMillis());

        String content = Files.readString(Path.of(csvPath));
        assertThat(content).contains("1,100000,0,0,");
    }

    @Test
    void should_loadSeedData_correctly() throws IOException {
        Files.writeString(Path.of(csvPath),
                "1,0,80000,1,3000\n");

        LastTradePriceCache cache = new LastTradePriceCache(16);
        FileReferencePriceStore store = new FileReferencePriceStore(csvPath);
        store.loadInto(cache);

        // Seeded with clobLastPx=0, rfqLastPx=80000
        assertThat(cache.getLastPrice(1)).isEqualTo(80000L);
    }
}
