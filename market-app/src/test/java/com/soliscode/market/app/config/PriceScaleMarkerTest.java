/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0290 (ADR 046 §5): a store written at another price scale is refused, never misread.
@Tag("unit")
class PriceScaleMarkerTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("an empty store is marked and opens again")
    void anEmptyStoreIsMarkedAndOpensAgain() throws IOException {
        Path root = dir.resolve("events");
        PriceScaleMarker.require(root, "event log");
        assertThat(Files.readString(root.resolve(PriceScaleMarker.FILE_NAME)).trim()).isEqualTo("9");
        Files.writeString(root.resolve("20261028.cq4"), "data");
        assertThatCode(() -> PriceScaleMarker.require(root, "event log")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a store holding only queue metadata holds no data")
    void aStoreHoldingOnlyQueueMetadataHoldsNoData() throws IOException {
        Files.writeString(dir.resolve("metadata.cq4t"), "meta");
        PriceScaleMarker.require(dir, "command log");
        assertThat(dir.resolve(PriceScaleMarker.FILE_NAME)).exists();
    }

    @Test
    @DisplayName("data with no marker was written at the old scale and is refused")
    void dataWithNoMarkerWasWrittenAtTheOldScaleAndIsRefused() throws IOException {
        Path segments = Files.createDirectories(dir.resolve("archive"));
        Files.writeString(segments.resolve("0-0.rec"), "data");
        assertThatThrownBy(() -> PriceScaleMarker.require(dir, "archive"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("holds data written before T-0290, at 4 price decimals")
                .hasMessageContaining("Start the archive empty");
        assertThat(dir.resolve(PriceScaleMarker.FILE_NAME)).doesNotExist();
    }

    @Test
    @DisplayName("another scales marker is refused")
    void anotherScalesMarkerIsRefused() throws IOException {
        Files.writeString(dir.resolve(PriceScaleMarker.FILE_NAME), "4\n");
        assertThatThrownBy(() -> PriceScaleMarker.require(dir, "book-change log"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is marked as written at 4 price decimals");
    }
}
