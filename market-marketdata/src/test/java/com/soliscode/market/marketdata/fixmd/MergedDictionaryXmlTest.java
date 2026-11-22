/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [MergedDictionaryXml]: the constructor's argument checks and the defensive
/// copy of the applied extensions.
@Tag("unit")
final class MergedDictionaryXmlTest {

    private static final byte[] XML = "<fix/>".getBytes(StandardCharsets.US_ASCII);

    @Test
    void holdsWhatItWasGivenAndCopiesTheExtensions() {
        final List<String> extensions = new ArrayList<>(List.of("W", "X"));
        final MergedDictionaryXml merged = new MergedDictionaryXml("fix44.std", XML, 120, 3, extensions);
        extensions.add("Y");

        assertThat(merged.formatId()).isEqualTo("fix44.std");
        assertThat(merged.mergedXml()).isSameAs(XML);
        assertThat(merged.baseTagCount()).isEqualTo(120);
        assertThat(merged.overlayAddedTagCount()).isEqualTo(3);
        assertThat(merged.appliedMessageExtensions()).containsExactly("W", "X");
    }

    @Test
    void aBlankFormatIdIsRefused() {
        assertThatThrownBy(() -> new MergedDictionaryXml("  ", XML, 0, 0, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("formatId must not be blank");
    }

    @Test
    void anEmptyDictionaryIsRefused() {
        assertThatThrownBy(() -> new MergedDictionaryXml("fmt", new byte[0], 0, 0, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("mergedXml must not be empty");
    }

    @Test
    void aNegativeBaseTagCountIsRefused() {
        assertThatThrownBy(() -> new MergedDictionaryXml("fmt", XML, -1, 0, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tag counts must be non-negative");
    }

    @Test
    void aNegativeOverlayTagCountIsRefused() {
        assertThatThrownBy(() -> new MergedDictionaryXml("fmt", XML, 0, -1, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tag counts must be non-negative");
    }
}
