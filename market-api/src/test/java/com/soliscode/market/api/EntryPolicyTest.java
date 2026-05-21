package com.soliscode.market.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class EntryPolicyTest {

    @Test
    void should_defineStrictAndStaged() {
        assertThat(EntryPolicy.values()).containsExactly(EntryPolicy.STRICT, EntryPolicy.STAGED);
    }

    @Test
    void should_haveDistinctConstants() {
        assertThat(EntryPolicy.STRICT).isNotEqualTo(EntryPolicy.STAGED);
    }

    @Test
    void should_resolveByName() {
        assertThat(EntryPolicy.valueOf("STRICT")).isSameAs(EntryPolicy.STRICT);
        assertThat(EntryPolicy.valueOf("STAGED")).isSameAs(EntryPolicy.STAGED);
    }
}
