package com.soliscode.market.rfq;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@Tag("unit")
class RfqProcessorPoolTest {

    private static final int MAX_RFQS = 4;

    private RfqProcessorPool pool;

    @BeforeEach
    void setUp() {
        pool = new RfqProcessorPool(MAX_RFQS, 10, new QuoteTypeEnforcer(false, 1));
    }

    @Test
    void should_haveFull_available_when_freshPool() {
        assertThat(pool.available()).isEqualTo(MAX_RFQS);
    }

    @Test
    void should_returnProcessor_when_claimCalled() {
        RfqProcessor processor = pool.claim();
        assertThat(processor).isNotNull();
    }

    @Test
    void should_decrementAvailable_when_claimCalled() {
        pool.claim();
        assertThat(pool.available()).isEqualTo(MAX_RFQS - 1);
    }

    @Test
    void should_returnNull_when_poolExhausted() {
        for (int i = 0; i < MAX_RFQS; i++) {
            pool.claim();
        }
        assertThat(pool.claim()).isNull();
    }

    @Test
    void should_incrementAvailable_when_releaseCalled() {
        RfqProcessor p = pool.claim();
        assertNotNull(p);
        int before = pool.available();
        pool.release(p);
        assertThat(pool.available()).isEqualTo(before + 1);
    }

    @Test
    void should_allowClaimAfterRelease_when_poolWasExhausted() {
        RfqProcessor p = pool.claim();
        assertNotNull(p);

        for (int i = 1; i < MAX_RFQS; i++) {
            pool.claim(); // drain rest
        }
        assertThat(pool.claim()).isNull();

        pool.release(p);
        assertThat(pool.claim()).isNotNull();
    }

    @Test
    void should_returnAllProcessorsToPool_when_allReleased() {
        RfqProcessor[] claimed = new RfqProcessor[MAX_RFQS];
        for (int i = 0; i < MAX_RFQS; i++) {
            claimed[i] = pool.claim();
        }
        for (RfqProcessor p : claimed) {
            pool.release(p);
        }
        assertThat(pool.available()).isEqualTo(MAX_RFQS);
    }
}
