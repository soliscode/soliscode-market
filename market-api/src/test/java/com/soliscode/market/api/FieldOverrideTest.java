package com.soliscode.market.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class FieldOverrideTest {

    @Test
    void keep_isKeepOnly_andNullValue() {
        FieldOverride<String> o = FieldOverride.keep();
        assertThat(o.state()).isEqualTo(FieldOverride.State.KEEP);
        assertThat(o.value()).isNull();
        assertThat(o.isKeep()).isTrue();
        assertThat(o.isClear()).isFalse();
        assertThat(o.isSet()).isFalse();
    }

    @Test
    void clear_isClearOnly_andNullValue() {
        FieldOverride<String> o = FieldOverride.clear();
        assertThat(o.state()).isEqualTo(FieldOverride.State.CLEAR);
        assertThat(o.value()).isNull();
        assertThat(o.isKeep()).isFalse();
        assertThat(o.isClear()).isTrue();
        assertThat(o.isSet()).isFalse();
    }

    @Test
    void set_isSetOnly_andCarriesValue() {
        FieldOverride<String> o = FieldOverride.set("v");
        assertThat(o.state()).isEqualTo(FieldOverride.State.SET);
        assertThat(o.value()).isEqualTo("v");
        assertThat(o.isKeep()).isFalse();
        assertThat(o.isClear()).isFalse();
        assertThat(o.isSet()).isTrue();
    }

    @Test
    void set_null_throws() {
        assertThatThrownBy(() -> FieldOverride.set(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-null");
    }
}
