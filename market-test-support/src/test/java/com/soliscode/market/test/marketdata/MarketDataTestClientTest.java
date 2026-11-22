/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.marketdata;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.Poller;
import com.soliscode.market.test.fix.FakeFixVenue;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The FIX-over-socket market-data client against [FakeFixVenue], a loopback socket.
@Tag("integration")
class MarketDataTestClientTest {

    private static final Duration WAIT = Duration.ofSeconds(5);

    private FakeFixVenue venue;
    private MarketDataTestClient client;

    @BeforeEach
    void setUp() {
        venue = new FakeFixVenue();
        client = new MarketDataTestClient(venue.host(), venue.port(), "MDCLIENT", "VENUE", 1);
        client.start(WAIT);
        venue.awaitInbound("A", WAIT);
    }

    @AfterEach
    void tearDown() {
        MarketDataTestClient.setThroughputLeanMode(false);
        client.stop();
        venue.close();
    }

    @Test
    void subscribeSendsASnapshotAndUpdatesRequestForBidsAndOffers() {
        String reqId = client.subscribeAndReturnReqId("AAPL");

        FixView request = venue.awaitInbound("V", WAIT);
        assertThat(request.getString(FixTags.MD_REQ_ID)).isEqualTo(reqId);
        assertThat(request.getChar(263)).isEqualTo('1');
        assertThat(request.getInt(265)).isZero();
        assertThat(request.getAll(FixTags.MD_ENTRY_TYPE)).containsExactly("0", "1");
        assertThat(request.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        assertThat(client.subscribeSendNanos(reqId)).isNotNull();
    }

    @Test
    void aSnapshotIsQueuedForItsSymbolAndItsFirstArrivalRecorded() {
        String reqId = client.subscribeAndReturnReqId("AAPL");
        venue.send("35=W|262=" + reqId + "|55=AAPL|268=2|269=0|270=10|271=5|269=1|270=11|271=6|");
        venue.send("35=W|262=" + reqId + "|55=MSFT|268=0|");

        FixView snapshot = client.awaitSnapshot("AAPL", WAIT);
        assertThat(snapshot.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        assertThat(client.firstSnapshotArrivalNanos(reqId)).isNotNull();
        assertThat(Poller.awaitCondition(() -> client.capturedSnapshots("MSFT").size() == 1, 5_000)).isTrue();
        assertThat(client.capturedSnapshots("AAPL")).hasSize(1);
        assertThat(client.capturedSnapshots("IBM")).isEmpty();
        assertThatThrownBy(() -> client.awaitSnapshot("AAPL", Duration.ofMillis(50)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("symbol=AAPL");
    }

    @Test
    void awaitSnapshotWithWaitsForTheShape() {
        client.subscribe("AAPL");
        venue.send("35=W|55=AAPL|268=1|269=0|270=10|271=5|");
        venue.send("35=W|55=AAPL|268=2|269=0|270=10|271=5|269=0|270=9|271=5|");

        FixView snapshot = client.awaitSnapshotWith("AAPL", 2, 0, WAIT);

        assertThat(snapshot.getInt(FixTags.NO_MD_ENTRIES)).isEqualTo(2);
    }

    @Test
    void anIncrementalIsQueuedForTheSymbolOfItsRequest() {
        String reqId = client.subscribeIncrementalAndReturnReqId("AAPL");
        FixView request = venue.awaitInbound("V", WAIT);
        assertThat(request.getInt(265)).isEqualTo(1);

        venue.send("35=X|262=" + reqId + "|268=1|279=0|269=0|83=7|270=10|271=5|");
        venue.send("35=X|262=OTHER|268=1|279=0|269=0|83=8|270=10|271=5|");
        venue.send("35=X|268=1|279=0|269=0|270=10|271=5|");

        FixView incremental = client.awaitIncremental("AAPL", WAIT);
        assertThat(incremental.getLong(FixTags.RPT_SEQ)).isEqualTo(7);
        assertThat(Poller.awaitCondition(() -> client.incrementalArrivalNanos(8) != null, 5_000)).isTrue();
        assertThat(client.incrementalArrivalNanos(7)).isNotNull();
        assertThat(client.incrementalArrivalNanos(reqId, 7)).isNotNull();
        assertThat(client.capturedIncrementalCount("AAPL")).isZero();
        assertThat(client.capturedIncrementalCount("IBM")).isZero();
        client.assertNoIncrementalWithin("AAPL", Duration.ofMillis(50));
        assertThatThrownBy(() -> client.awaitIncremental("AAPL", Duration.ofMillis(50)))
                .isInstanceOf(AssertionError.class);

        client.clearLatencyTaps();
        assertThat(client.incrementalArrivalNanos(7)).isNull();
    }

    @Test
    void aRejectIsQueued() {
        venue.send("35=Y|262=R9|281=0|");

        assertThat(client.awaitMarketDataRequestReject(WAIT).getString(FixTags.MD_REQ_ID)).isEqualTo("R9");
        assertThatThrownBy(() -> client.awaitMarketDataRequestReject(Duration.ofMillis(50)))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void theNegativeAssertionsFailWhenAMessageArrives() {
        client.subscribeIncremental("AAPL");
        String reqId = venue.awaitInbound("V", WAIT).getString(FixTags.MD_REQ_ID);
        venue.send("35=W|55=AAPL|268=0|");
        venue.send("35=X|262=" + reqId + "|268=0|");

        assertThatThrownBy(() -> client.assertNoSnapshotWithin("AAPL", WAIT))
                .isInstanceOf(AssertionError.class).hasMessageContaining("but received one");
        assertThatThrownBy(() -> client.assertNoIncrementalWithin("AAPL", WAIT))
                .isInstanceOf(AssertionError.class).hasMessageContaining("Unexpected");
        client.assertNoSnapshotWithin("AAPL", Duration.ofMillis(20));
    }

    @Test
    void leanModeCountsButDoesNotKeep() {
        MarketDataTestClient.resetThroughputCounters();
        MarketDataTestClient.setThroughputLeanMode(true);
        client.subscribe("AAPL");
        venue.send("35=W|55=AAPL|268=0|");
        venue.send("35=X|262=R|268=0|");

        assertThat(Poller.awaitCondition(() -> MarketDataTestClient.THROUGHPUT_RECEIVED_INCREMENTAL.get() == 1,
                5_000)).isTrue();
        assertThat(MarketDataTestClient.THROUGHPUT_RECEIVED_SNAPSHOT.get()).isEqualTo(1);
        assertThat(client.capturedSnapshots("AAPL")).isEmpty();
    }

    @Test
    void drainAndClearEmptiesTheQueues() {
        client.subscribe("AAPL");
        venue.send("35=W|55=AAPL|268=0|");
        assertThat(Poller.awaitCondition(() -> !client.capturedSnapshots("AAPL").isEmpty(), 5_000)).isTrue();
        venue.send("35=Y|262=R9|281=0|");

        client.drainAndClear(Duration.ofMillis(100));

        assertThat(client.capturedSnapshots("AAPL")).isEmpty();
        assertThatThrownBy(() -> client.awaitSnapshot("AAPL", Duration.ofMillis(20)))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void unsubscribeSendsADisableRequestWithoutAnUpdateType() {
        client.unsubscribe("AAPL");

        FixView request = venue.awaitInbound("V", WAIT);
        assertThat(request.getChar(263)).isEqualTo('2');
        assertThat(request.isSetField(265)).isFalse();
    }

    @Test
    void aTestRequestIsAnsweredAndHeartbeatsAreSent() {
        venue.send("35=1|");
        venue.send("35=1|112=PING|");

        FixView heartbeat = venue.awaitInbound("0", WAIT);
        while (!heartbeat.isSetField(FixTags.TEST_REQ_ID)) {
            heartbeat = venue.awaitInbound("0", WAIT);
        }
        assertThat(heartbeat.getString(FixTags.TEST_REQ_ID)).isEqualTo("PING");
    }

    @Test
    void stopLogsOutAndASecondStopDoesNothing() {
        client.stop();

        assertThat(venue.awaitInbound("5", WAIT).msgType()).isEqualTo("5");
        client.stop();
    }

    @Test
    void aLogonNotAnsweredInTimeFails() {
        try (FakeFixVenue mute = new FakeFixVenue()) {
            mute.answerLogon(false);
            MarketDataTestClient silent = new MarketDataTestClient(mute.host(), mute.port(), "SILENT", "VENUE");

            assertThatThrownBy(() -> silent.start(Duration.ofMillis(200)))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("sender=SILENT");
        }
    }

    @Test
    void connectingWhereNoVenueListensFails() {
        FakeFixVenue gone = new FakeFixVenue();
        int port = gone.port();
        gone.close();
        MarketDataTestClient nowhere = new MarketDataTestClient(gone.host(), port, "NOWHERE", "VENUE");

        assertThatThrownBy(nowhere::start).isInstanceOf(java.io.UncheckedIOException.class);
    }

    @Test
    void aDroppedConnectionEndsTheReaderAndSendsFail() {
        venue.dropConnection();

        assertThat(Poller.awaitCondition(() -> {
            try {
                client.subscribe("AAPL");
                return false;
            } catch (final java.io.UncheckedIOException e) {
                return true;
            }
        }, 5_000)).isTrue();
    }
}
