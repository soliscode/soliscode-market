/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0152 — the #135 concurrent-send regression, pinned at the writer:
/// N threads hammering one Session through [SessionOutboundWriter] must
/// never overlap inside `trySend` (overlap is what corrupted Artio's
/// shared `FixMessageEncoder` and threw IndexOutOfBounds in production).
@Tag("unit")
class SessionOutboundWriterConcurrencyTest {

    private static final int THREADS = 6;
    private static final int SENDS_PER_THREAD = 5_000;

    @Test
    void concurrentSendsNeverOverlapInsideTrySend() throws Exception {
        AtomicBoolean inSend = new AtomicBoolean(false);
        AtomicInteger overlaps = new AtomicInteger();
        AtomicInteger delivered = new AtomicInteger();

        Session session = mock(Session.class);
        when(session.trySend(any(Encoder.class))).thenAnswer((InvocationOnMock inv) -> {
            if (!inSend.compareAndSet(false, true)) {
                overlaps.incrementAndGet();
            }
            delivered.incrementAndGet();
            inSend.set(false);
            return 1L;
        });
        Encoder encoder = mock(Encoder.class);

        CountDownLatch start = new CountDownLatch(1);
        Thread[] threads = new Thread[THREADS];
        for (int t = 0; t < THREADS; t++) {
            threads[t] = new Thread(() -> {
                try {
                    start.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < SENDS_PER_THREAD; i++) {
                    SessionOutboundWriter.send(session, encoder);
                }
            }, "t0152-sender-" + t);
            threads[t].start();
        }
        start.countDown();
        for (final Thread t : threads) {
            t.join(30_000);
        }

        assertThat(overlaps.get()).as("overlapping trySend invocations").isZero();
        assertThat(delivered.get()).isEqualTo(THREADS * SENDS_PER_THREAD);
    }
}
