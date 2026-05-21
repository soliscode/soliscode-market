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

/// AC-SL-02, AC-SL-02b: SessionEventLogWatermark read/write/fsync tests.
@Tag("unit")
class SessionEventLogWatermarkTest {

    private Path tempDir;
    private String watermarkPath;

    @BeforeEach
    void setUp() throws IOException {
        tempDir = Files.createTempDirectory("watermark-test");
        watermarkPath = tempDir.resolve("watermark.dat").toString();
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.walk(tempDir)
                .sorted(Comparator.reverseOrder())
                .forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // best effort cleanup
                    }
                });
    }

    // AC-SL-02: read returns stored position
    @Test
    void should_readStoredPosition_after_advance() throws IOException {
        SessionEventLogWatermark watermark = new SessionEventLogWatermark(watermarkPath);
        watermark.open();
        watermark.advance(42L);

        SessionEventLogWatermark reader = new SessionEventLogWatermark(watermarkPath);
        reader.open();
        assertThat(reader.read()).isEqualTo(42L);

        watermark.close();
        reader.close();
    }

    // AC-SL-02: advance persists via fsync
    @Test
    void should_persistPositionToDisk_when_advanceCalled() throws IOException {
        SessionEventLogWatermark watermark = new SessionEventLogWatermark(watermarkPath);
        watermark.open();
        watermark.advance(12345L);

        assertThat(Files.exists(Path.of(watermarkPath))).isTrue();
        assertThat(Files.size(Path.of(watermarkPath))).isEqualTo(8L);
        watermark.close();
    }

    // AC-SL-02b: absent file returns 0
    @Test
    void should_returnZero_when_fileAbsent() {
        SessionEventLogWatermark watermark = new SessionEventLogWatermark(
                tempDir.resolve("nonexistent.dat").toString());
        assertThat(watermark.read()).isEqualTo(0L);
        watermark.close();
    }

    // AC-SL-02b: corrupt file (too short) returns 0
    @Test
    void should_returnZero_when_fileTooShort() throws IOException {
        Path path = Path.of(watermarkPath);
        Files.write(path, new byte[]{1, 2, 3});

        SessionEventLogWatermark watermark = new SessionEventLogWatermark(watermarkPath);
        watermark.open();
        assertThat(watermark.read()).isEqualTo(0L);
        watermark.close();
    }

    // AC-SL-02: large position round-trip
    @Test
    void should_readRoundTripLargePosition() throws IOException {
        SessionEventLogWatermark watermark = new SessionEventLogWatermark(watermarkPath);
        watermark.open();
        long largeVal = Long.MAX_VALUE - 1;
        watermark.advance(largeVal);

        SessionEventLogWatermark reader = new SessionEventLogWatermark(watermarkPath);
        reader.open();
        assertThat(reader.read()).isEqualTo(largeVal);

        watermark.close();
        reader.close();
    }

    @Test
    void should_updatePosition_on_multipleAdvances() throws IOException {
        SessionEventLogWatermark watermark = new SessionEventLogWatermark(watermarkPath);
        watermark.open();
        watermark.advance(10L);
        watermark.advance(20L);
        watermark.advance(30L);

        SessionEventLogWatermark reader = new SessionEventLogWatermark(watermarkPath);
        reader.open();
        assertThat(reader.read()).isEqualTo(30L);

        watermark.close();
        reader.close();
    }

    @Test
    void should_handleZeroPosition() throws IOException {
        SessionEventLogWatermark watermark = new SessionEventLogWatermark(watermarkPath);
        watermark.open();
        watermark.advance(0L);

        SessionEventLogWatermark reader = new SessionEventLogWatermark(watermarkPath);
        reader.open();
        assertThat(reader.read()).isEqualTo(0L);

        watermark.close();
        reader.close();
    }
}
