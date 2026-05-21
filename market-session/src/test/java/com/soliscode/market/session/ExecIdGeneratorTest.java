package com.soliscode.market.session;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class ExecIdGeneratorTest {

    @Test
    void should_returnMonotonicallyIncreasingIds() {
        ExecIdGenerator gen = new ExecIdGenerator(0L);
        long prev = Long.parseLong(gen.next());
        for (int i = 0; i < 100; i++) {
            long next = Long.parseLong(gen.next());
            assertThat(next).isGreaterThan(prev);
            prev = next;
        }
    }

    @Test
    void should_neverRepeat_inSequence() {
        ExecIdGenerator gen = new ExecIdGenerator(0L);
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String id = gen.next();
            assertThat(seen.add(id)).isTrue();
        }
    }

    @Test
    void should_returnDecimalStringFormat() {
        ExecIdGenerator gen = new ExecIdGenerator(0L);
        String id = gen.next();
        assertThat(id).matches("\\d+");
    }

    @Test
    void should_startFromInitialValuePlusOne() {
        ExecIdGenerator gen = new ExecIdGenerator(100L);
        assertThat(gen.next()).isEqualTo("101");
    }
}
