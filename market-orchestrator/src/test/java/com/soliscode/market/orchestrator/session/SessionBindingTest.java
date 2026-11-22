/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.session;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [SessionBinding]'s validation.
@Tag("unit")
class SessionBindingTest {

    @Test
    @DisplayName("a session binding requires a region, an active host and an operator")
    void requiredFields() {
        rejects(() -> new SessionBinding(null, "h", 0L, "op"), "region required");
        rejects(() -> new SessionBinding(" ", "h", 0L, "op"), "region required");
        rejects(() -> new SessionBinding("r", null, 0L, "op"), "activeHostId required");
        rejects(() -> new SessionBinding("r", "", 0L, "op"), "activeHostId required");
        rejects(() -> new SessionBinding("r", "h", 0L, null), "boundByOperator required");
        rejects(() -> new SessionBinding("r", "h", 0L, " "), "boundByOperator required");
        assertThat(new SessionBinding("r", "h", 0L, "op").activeHostId()).isEqualTo("h");
    }

    private static void rejects(final ThrowingCallable construct, final String message) {
        assertThatThrownBy(construct).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
