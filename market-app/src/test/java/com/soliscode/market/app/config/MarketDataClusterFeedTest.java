/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.cluster.MarketDataStreamReader;
import com.soliscode.market.marketdata.ClusterFeedSequence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0266 / T-0423 — the market-data cluster feed's turn: every shard's reader is polled, a
/// failed poll does not stop the others, and the feed is ready once every shard has refreshed.
@Tag("unit")
final class MarketDataClusterFeedTest {

    private final MarketDataStreamReader first = mock(MarketDataStreamReader.class);
    private final MarketDataStreamReader second = mock(MarketDataStreamReader.class);
    private final MarketDataClusterFeed feed =
            new MarketDataClusterFeed(mock(MatchingEventListener.class), new ClusterFeedSequence());

    @Test
    @DisplayName("a turn polls every shard and a failed poll does not stop the others")
    void aTurnPollsEveryShardAndAFailedPollDoesNotStopTheOthers() {
        when(first.poll(anyInt())).thenThrow(new IllegalStateException("shard down")).thenReturn(1);
        when(second.poll(anyInt())).thenReturn(4);
        feed.addReader(first);
        feed.addReader(second);

        assertThat(feed.pollOnce()).isEqualTo(4);
        assertThat(feed.pollOnce()).isEqualTo(5);
        verify(second, org.mockito.Mockito.times(2)).poll(256);
    }

    @Test
    @DisplayName("the feed is ready once every shard has refreshed, and stays ready")
    void theFeedIsReadyOnceEveryShardHasRefreshedAndStaysReady() {
        when(first.refreshed()).thenReturn(true);
        when(second.refreshed()).thenReturn(false, true, false);
        feed.addReader(first);
        feed.addReader(second);

        feed.pollOnce();
        assertThat(feed.ready()).isFalse();
        feed.pollOnce();
        assertThat(feed.ready()).isTrue();
        feed.pollOnce();

        assertThat(feed.ready()).isTrue();
        verify(second, org.mockito.Mockito.times(2)).refreshed();
    }

    @Test
    @DisplayName("a poll failing while the feed closes is not reported and the readers are closed")
    void aPollFailingWhileTheFeedClosesIsNotReportedAndTheReadersAreClosed() throws Exception {
        when(first.poll(anyInt())).thenThrow(new IllegalStateException("closed"));
        feed.addReader(first);
        feed.close();

        assertThat(feed.pollOnce()).isZero();
        verify(first).close();
    }

    @Test
    @DisplayName("the feed thread polls until closed")
    void theFeedThreadPollsUntilClosed() throws Exception {
        when(first.poll(anyInt())).thenReturn(0);
        feed.addReader(first);

        feed.start();

        verify(first, timeout(5_000).atLeast(2)).poll(256);
        feed.close();
        verify(first).close();
    }
}
