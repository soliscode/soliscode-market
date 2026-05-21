package com.soliscode.market.marketdata.fixmd;

import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

final class MdFixWriterPoolTest {

    @Test
    void writerForReturnsSameWriterForSameSession() {
        final MdFixWriterPool pool = newPool(4);
        final Session session = newSession("CLIENT-A");
        assertThat(pool.writerFor(session)).isSameAs(pool.writerFor(session));
    }

    @Test
    void writerForDistributesAcrossPool() {
        final MdFixWriterPool pool = newPool(4);
        final Set<Integer> indices = new java.util.HashSet<>();
        for (int i = 0; i < 64; i++) {
            indices.add(pool.writerFor(newSession("CLIENT-" + i)).writerIndex());
        }
        assertThat(indices).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    void writerForHandlesNegativeHashes() {
        final MdFixWriterPool pool = newPool(3);
        // Strings hashing to negatives shouldn't crash the modulo
        final MdFixWriter w = pool.writerFor(newSession("￿￿"));
        assertThat(w.writerIndex()).isBetween(0, 2);
    }

    private static MdFixWriterPool newPool(final int count) {
        final MdFixPluginRegistry registry = mock(MdFixPluginRegistry.class);
        final MdFixMessageSink sink = (msg, id) -> { };
        final MdFixMetrics metrics = new MdFixMetrics(new SimpleMeterRegistry());
        return MdFixWriterPool.create(count, 8, 8, registry, sink, metrics, 256);
    }

    private static Session newSession(final String targetCompId) {
        return new Session(targetCompId, "MARKET", 1, SessionType.MARKET_DATA, Set.of(),
                false, false, 0L, 0L);
    }
}
