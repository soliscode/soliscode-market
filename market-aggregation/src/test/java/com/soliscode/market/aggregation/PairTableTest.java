/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.PublishedTotals.Pair;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0584 (ADR 058, section 4): the table from a key to a pair that the order-entry threads read
/// without a lock while the totals thread writes it.
@Tag("unit")
class PairTableTest {

    private final PairTable table = new PairTable();

    @Test
    @DisplayName("an absent key reads as ZERO; a put is read back, and a second put overwrites it")
    void putAndOverwrite() {
        assertThat(table.get(42L)).isSameAs(Pair.ZERO);

        table.put(42L, new Pair(1L, 2L));
        table.put(-7L, new Pair(3L, 4L));
        assertThat(table.get(42L)).isEqualTo(new Pair(1L, 2L));
        assertThat(table.get(-7L)).isEqualTo(new Pair(3L, 4L));
        assertThat(table.get(43L)).isEqualTo(Pair.ZERO);

        table.put(42L, new Pair(5L, 6L));
        assertThat(table.get(42L)).isEqualTo(new Pair(5L, 6L));

        table.clear();
        assertThat(table.get(42L)).isEqualTo(Pair.ZERO);
        assertThat(table.get(-7L)).isEqualTo(Pair.ZERO);
    }

    @Test
    @DisplayName("growth far past the first capacity keeps every key, keys that differ only in their high bits "
            + "among them")
    void growthKeepsEveryKey() {
        int count = 20_000;
        for (int i = 0; i < count; i++) {
            table.put(key(i), new Pair(i, -i));
        }
        for (int i = 0; i < count; i++) {
            assertThat(table.get(key(i))).as("key " + i).isEqualTo(new Pair(i, -i));
        }
        assertThat(table.get(key(count))).isEqualTo(Pair.ZERO);
    }

    /// An account and instrument key, as the copy makes them: the account in the high half.
    private static long key(final int i) {
        return ((long) (i % 100) << 32) | (i / 100);
    }

    @Test
    @DisplayName("a reader looping get() while the writer grows the table and overwrites values never sees "
            + "another key's value")
    void aReaderNeverSeesAWrongValue() throws InterruptedException {
        int count = 50_000;
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<String> wrong = new AtomicReference<>();
        AtomicLong reads = new AtomicLong();
        Thread reader = new Thread(() -> {
            long n = 0;
            int i = 0;
            while (!done.get() && wrong.get() == null) {
                Pair value = table.get(key(i));
                if (value != Pair.ZERO && value.first() != i) {
                    wrong.set("key " + i + " read " + value);
                }
                i = (i + 7) % count;
                n++;
            }
            reads.set(n);
        });
        reader.start();
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < count; i++) {
                table.put(key(i), new Pair(i, round));
            }
            if (round < 2) {
                table.clear();
            }
        }
        done.set(true);
        reader.join(10_000);

        assertThat(reader.isAlive()).isFalse();
        assertThat(wrong.get()).isNull();
        assertThat(reads.get()).isPositive();
        assertThat(table.get(key(count - 1))).isEqualTo(new Pair(count - 1, 2));
    }
}
