/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.matching.SnapshotBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0511 — the list of a log's incarnations.
@Tag("unit")
class LogIncarnationsTest {

    @Test
    @DisplayName("an empty list has no incarnation, and the last one added is the current one")
    void theLastOneAddedIsTheCurrentOne() {
        LogIncarnations list = new LogIncarnations();
        assertThat(list.isEmpty()).isTrue();
        assertThat(list.current()).isZero();
        assertThat(list.parent()).isZero();
        assertThat(list.boundary()).isZero();

        list.add(11L, 1L, 0L, 0L, 1L);
        assertThat(list.isEmpty()).isFalse();
        assertThat(list.current()).isEqualTo(11L);
        assertThat(list.parent()).as("the log's first has no parent").isZero();

        list.add(22L, 500L, 9_000L, 8_000L, 700L);
        assertThat(list.size()).isEqualTo(2);
        assertThat(list.current()).isEqualTo(22L);
        assertThat(list.parent()).isEqualTo(11L);
        assertThat(list.boundary()).isEqualTo(8_000L);
    }

    @Test
    @DisplayName("0 and -1 are never incarnations: they mean none in the SBE schemas")
    void zeroAndMinusOneAreNeverIncarnations() {
        assertThatThrownBy(() -> new LogIncarnations().add(0L, 1L, 0L, 0L, 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LogIncarnations().add(-1L, 1L, 0L, 0L, 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(LogIncarnations.isValid(0L)).isFalse();
        assertThat(LogIncarnations.isValid(-1L)).as("FIXP's null for an optional uint64").isFalse();
        assertThat(LogIncarnations.isValid(1L)).isTrue();
        assertThat(LogIncarnations.isValid(Long.MIN_VALUE)).isTrue();
    }

    @Test
    @DisplayName("a number clashes with one of the list's if their low 60 bits are equal")
    void aNumberClashesByItsLowSixtyBits() {
        LogIncarnations list = new LogIncarnations();
        list.add(0x0123_4567_89AB_CDEFL, 1L, 0L, 0L, 1L);
        list.add(0x0FED_CBA9_8765_4321L, 9L, 100L, 90L, 40L);

        assertThat(list.clashes(0x0123_4567_89AB_CDEFL)).isTrue();
        assertThat(list.clashes(0xF123_4567_89AB_CDEFL)).as("only the top four bits differ").isTrue();
        assertThat(list.clashes(0x7FED_CBA9_8765_4321L)).as("the second one's low bits").isTrue();
        assertThat(list.clashes(0x0123_4567_89AB_CDEEL)).isFalse();
    }

    @Test
    @DisplayName("the list survives a snapshot, and grows past its first size")
    void theListSurvivesASnapshot() {
        LogIncarnations list = new LogIncarnations();
        for (int i = 1; i <= 9; i++) {
            list.add(1_000L + i, i * 10L, i * 100L, i * 90L, i * 7L);
        }
        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(false);
        list.write(out);
        byte[] bytes = out.toByteArray();

        LogIncarnations read = new LogIncarnations();
        read.add(5L, 1L, 0L, 0L, 1L);
        read.read(SnapshotBuffer.forReading(bytes, 0, bytes.length));

        assertThat(read.size()).isEqualTo(9);
        assertThat(read.current()).isEqualTo(1_009L);
        assertThat(read.parent()).isEqualTo(1_008L);
        assertThat(read.boundary()).isEqualTo(810L);
        assertThat(read.clashes(5L)).as("what it held before is gone").isFalse();
        assertThat(read.clashes(1_001L)).isTrue();
        read.add(2_000L, 100L, 1_000L, 900L, 300L);
        assertThat(read.current()).isEqualTo(2_000L);
    }
}
