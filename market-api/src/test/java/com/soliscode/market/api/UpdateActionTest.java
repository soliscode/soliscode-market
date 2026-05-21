package com.soliscode.market.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests for `UpdateAction` FIX wire-value mapping (Feature 026, Rule IMD-05).
@Tag("unit")
class UpdateActionTest {

    @Test
    void should_returnFixWireValue_forEachAction() {
        assertThat(UpdateAction.ADD.fixWireValue()).isEqualTo(0);
        assertThat(UpdateAction.MODIFY.fixWireValue()).isEqualTo(1);
        assertThat(UpdateAction.DELETE.fixWireValue()).isEqualTo(2);
    }

    @Test
    void should_resolveFromFixWireValue_forValidInput() {
        assertThat(UpdateAction.fromFixWireValue(0)).isEqualTo(UpdateAction.ADD);
        assertThat(UpdateAction.fromFixWireValue(1)).isEqualTo(UpdateAction.MODIFY);
        assertThat(UpdateAction.fromFixWireValue(2)).isEqualTo(UpdateAction.DELETE);
    }

    @Test
    void should_throwOnFromFixWireValue_forInvalidInput() {
        assertThatThrownBy(() -> UpdateAction.fromFixWireValue(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> UpdateAction.fromFixWireValue(3))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
