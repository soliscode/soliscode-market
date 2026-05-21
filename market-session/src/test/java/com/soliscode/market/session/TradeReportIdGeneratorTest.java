package com.soliscode.market.session;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class TradeReportIdGeneratorTest {

    @Test
    void should_produceMonotonicIds() {
        TradeReportIdGenerator gen = new TradeReportIdGenerator(0);
        String first = gen.next();
        String second = gen.next();
        assertThat(Long.parseLong(second)).isGreaterThan(Long.parseLong(first));
    }

    @Test
    void should_neverRepeat() {
        TradeReportIdGenerator gen = new TradeReportIdGenerator(0);
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            assertThat(ids.add(gen.next())).isTrue();
        }
    }

    @Test
    void should_returnDecimalStringFormat() {
        TradeReportIdGenerator gen = new TradeReportIdGenerator(0);
        String id = gen.next();
        assertThat(id).matches("\\d+");
    }

    @Test
    void should_startFromInitialValue() {
        TradeReportIdGenerator gen = new TradeReportIdGenerator(100);
        assertThat(gen.next()).isEqualTo("101");
        assertThat(gen.current()).isEqualTo(101);
    }
}
