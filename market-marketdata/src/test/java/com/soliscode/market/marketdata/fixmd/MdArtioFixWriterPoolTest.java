/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0121 — parity with [MdFixWriterPoolTest] for the Artio writer pool.
/// Affinity by `targetCompId().hashCode()` modulo size is load-bearing
/// because it pins per-session FIX `MsgSeqNum` writes to a single
/// thread; if the routing function ever drifts, two writers will race
/// on the same session.
final class MdArtioFixWriterPoolTest {

    @Test
    void writerForReturnsSameWriterForSameSession() {
        final MdArtioFixWriterPool pool = newPool(4);
        final Session session = newSession("CLIENT-A");
        assertThat(pool.writerFor(session)).isSameAs(pool.writerFor(session));
    }

    @Test
    void writerForDistributesAcrossPool() {
        final MdArtioFixWriterPool pool = newPool(4);
        final Set<Integer> indices = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            indices.add(pool.writerFor(newSession("CLIENT-" + i)).writerIndex());
        }
        assertThat(indices).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    void writerForHandlesNegativeHashes() {
        final MdArtioFixWriterPool pool = newPool(3);
        // Strings whose hashCode is negative shouldn't crash the modulo.
        final MdArtioFixWriter w = pool.writerFor(newSession("￿￿"));
        assertThat(w.writerIndex()).isBetween(0, 2);
    }

    @Test
    void rejectsZeroWriterCount() {
        final ArtioSessionResolver resolver = sub -> null;
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        assertThatThrownBy(() -> MdArtioFixWriterPool.create(0, 8, 8, resolver, metrics, 256,
                TestArtioFrameSenders.UNSERIALISED))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static MdArtioFixWriterPool newPool(final int count) {
        final ArtioSessionResolver resolver = sub -> null;
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        return MdArtioFixWriterPool.create(count, 8, 8, resolver, metrics, 256, TestArtioFrameSenders.UNSERIALISED);
    }

    private static Session newSession(final String targetCompId) {
        return new Session(targetCompId, "MARKET", 1, SessionType.MARKET_DATA, Set.of(),
                false, false, 0L, 0L);
    }
}
