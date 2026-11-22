/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0197 — topic naming (ADR-037 §3).
class FeedTopicsTest {

    private final FeedTopics topics = new FeedTopics("market", "XNAS");

    @Test
    @DisplayName("state and event topics follow the naming rule")
    void stateAndEventTopicsFollowTheNamingRule() {
        assertThat(topics.state("trade-stats")).isEqualTo("market.XNAS.state.trade-stats");
        assertThat(topics.events("trades")).isEqualTo("market.XNAS.events.trades");
        assertThat(topics.isState("market.XNAS.state.book")).isTrue();
        assertThat(topics.isState("market.XNAS.events.trades")).isFalse();
        assertThat(topics.isState("market.OTHER.state.book")).isFalse();
    }

    @Test
    @DisplayName("segments may not contain a dot or be blank")
    void segmentsMayNotContainADotOrBeBlank() {
        assertThatThrownBy(() -> new FeedTopics("market", "X.NAS")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FeedTopics("", "XNAS")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> topics.state("a.b")).isInstanceOf(IllegalArgumentException.class);
    }
}
