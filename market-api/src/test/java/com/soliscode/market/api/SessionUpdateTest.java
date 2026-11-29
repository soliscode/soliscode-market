/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [SessionUpdate]'s emptiness (split from `SessionTest` when [Session] moved to market-plugin-api,
/// T-0413).
@Tag("unit")
class SessionUpdateTest {

    @Test
    void sessionUpdateIsEmptyWhenAllFieldsNull() {
        SessionUpdate empty = new SessionUpdate(null, null);
        assertThat(empty.isEmpty()).isTrue();
    }

    @Test
    void sessionUpdateNotEmptyWhenAnyFieldSet() {
        SessionUpdate cod = new SessionUpdate(null, true);
        assertThat(cod.isEmpty()).isFalse();
    }
}
