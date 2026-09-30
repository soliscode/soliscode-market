package com.soliscode.market.eventfeed.kafka;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0197 — topic naming (ADR-037 §3).
class FeedTopicsTest {

    private final FeedTopics topics = new FeedTopics("market", "XNAS");

    @Test
    void stateAndEventTopics_followTheNamingRule() {
        assertThat(topics.state("trade-stats")).isEqualTo("market.XNAS.state.trade-stats");
        assertThat(topics.events("trades")).isEqualTo("market.XNAS.events.trades");
        assertThat(topics.isState("market.XNAS.state.book")).isTrue();
        assertThat(topics.isState("market.XNAS.events.trades")).isFalse();
        assertThat(topics.isState("market.OTHER.state.book")).isFalse();
    }

    @Test
    void segmentsMayNotContainADot_orBeBlank() {
        assertThatThrownBy(() -> new FeedTopics("market", "X.NAS")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FeedTopics("", "XNAS")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> topics.state("a.b")).isInstanceOf(IllegalArgumentException.class);
    }
}
