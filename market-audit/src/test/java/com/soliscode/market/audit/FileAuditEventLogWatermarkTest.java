package com.soliscode.market.audit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class FileAuditEventLogWatermarkTest {

    private Path tempDir;

    @BeforeEach
    void setUp(final @TempDir Path tempDirArg) {
        this.tempDir = tempDirArg;
    }

    @Test
    void should_returnNegativeOne_whenNoWatermarkFileExists() {
        FileAuditEventLogWatermark wm = new FileAuditEventLogWatermark(tempDir, 0);
        assertThat(wm.lastCommittedPosition()).isEqualTo(-1L);
    }

    @Test
    void should_persistAndReadPosition() {
        FileAuditEventLogWatermark wm = new FileAuditEventLogWatermark(tempDir, 0);
        wm.advance(42L);
        // Create a new instance to verify disk persistence
        FileAuditEventLogWatermark wm2 = new FileAuditEventLogWatermark(tempDir, 0);
        assertThat(wm2.lastCommittedPosition()).isEqualTo(42L);
    }

    @Test
    void should_advanceMonotonically() {
        FileAuditEventLogWatermark wm = new FileAuditEventLogWatermark(tempDir, 0);
        wm.advance(10L);
        wm.advance(20L);
        assertThat(wm.lastCommittedPosition()).isEqualTo(20L);
    }

    @Test
    void should_throwOnNonMonotonicAdvance() {
        FileAuditEventLogWatermark wm = new FileAuditEventLogWatermark(tempDir, 0);
        wm.advance(10L);
        assertThatThrownBy(() -> wm.advance(5L))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must advance");
    }

    @Test
    void should_throwOnSamePositionAdvance() {
        FileAuditEventLogWatermark wm = new FileAuditEventLogWatermark(tempDir, 0);
        wm.advance(10L);
        assertThatThrownBy(() -> wm.advance(10L))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void should_flushCurrentPosition() {
        FileAuditEventLogWatermark wm = new FileAuditEventLogWatermark(tempDir, 0);
        wm.advance(100L);
        wm.flush();
        FileAuditEventLogWatermark wm2 = new FileAuditEventLogWatermark(tempDir, 0);
        assertThat(wm2.lastCommittedPosition()).isEqualTo(100L);
    }

    @Test
    void should_useSeparateFiles_perShard() {
        FileAuditEventLogWatermark shard0 = new FileAuditEventLogWatermark(tempDir, 0);
        FileAuditEventLogWatermark shard1 = new FileAuditEventLogWatermark(tempDir, 1);
        shard0.advance(10L);
        shard1.advance(99L);
        assertThat(shard0.lastCommittedPosition()).isEqualTo(10L);
        assertThat(shard1.lastCommittedPosition()).isEqualTo(99L);
    }

    @Test
    void should_handleCorruptWatermarkFile() throws IOException {
        Files.writeString(tempDir.resolve("shard-0.watermark"), "not_a_number");
        FileAuditEventLogWatermark wm = new FileAuditEventLogWatermark(tempDir, 0);
        assertThat(wm.lastCommittedPosition()).isEqualTo(-1L);
    }
}
