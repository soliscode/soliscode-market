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

/// The resuming market-data client against [FakeFixVenue], a loopback socket.
@Tag("integration")
class ResumingMarketDataClientTest {

    private static final Duration WAIT = Duration.ofSeconds(5);

    private FakeFixVenue venue;
    private ResumingMarketDataClient client;

    @BeforeEach
    void setUp() {
        venue = new FakeFixVenue();
        client = new ResumingMarketDataClient("MDCLIENT", "VENUE");
        assertThat(client.connect(venue.host(), venue.port(), true, WAIT)).isTrue();
        venue.awaitInbound("A", WAIT);
    }

    @AfterEach
    void tearDown() {
        client.close();
        venue.close();
    }

    @Test
    void theLogonIsFollowedAndASubscriptionsSnapshotsAreQueued() {
        assertThat(client.connected()).isTrue();
        assertThat(client.logons()).isEqualTo(1);
        assertThat(client.lastLogonSeqNum()).isEqualTo(1);

        String reqId = client.subscribe("AAPL");
        FixView request = venue.awaitInbound("V", WAIT);
        assertThat(request.getString(FixTags.MD_REQ_ID)).isEqualTo(reqId);
        assertThat(request.getString(FixTags.SYMBOL)).isEqualTo("AAPL");

        venue.send("35=W|55=AAPL|268=1|269=0|270=10|271=5|");
        venue.send("35=W|268=0|");
        FixView snapshot = client.awaitSnapshot("AAPL", WAIT);
        assertThat(snapshot).isNotNull();
        assertThat(snapshot.getString(FixTags.MD_ENTRY_PX)).isEqualTo("10");
        assertThat(Poller.awaitCondition(() -> client.expectedInbound() == 4, 5_000)).isTrue();
        assertThat(client.awaitSnapshot("AAPL", Duration.ofMillis(30))).isNull();

        venue.send("35=W|55=AAPL|268=0|");
        // Taken once the heartbeat after it is.
        venue.send("35=0|");
        assertThat(Poller.awaitCondition(() -> client.expectedInbound() == 6, 5_000)).isTrue();
        client.clearSnapshots();
        assertThat(client.awaitSnapshot("AAPL", Duration.ofMillis(30))).isNull();
    }

    @Test
    void aMessageBeyondTheNextExpectedOneAsksForTheGap() {
        venue.nextSeqNum(6);
        venue.send("35=0|");

        FixView resend = venue.awaitInbound("2", WAIT);
        assertThat(resend.getInt(7)).isEqualTo(2);
        assertThat(client.resendRequests()).isEqualTo(1);
        assertThat(Poller.awaitCondition(() -> client.expectedInbound() == 7, 5_000)).isTrue();
    }

    @Test
    void aMessageBelowTheExpectedOneIsASequenceErrorUnlessResent() {
        venue.sendRaw("35=W|34=1|43=Y|55=AAPL|268=0|");
        venue.sendRaw("35=W|34=1|55=AAPL|268=0|");

        assertThat(Poller.awaitCondition(() -> client.sequenceErrors() == 1, 5_000)).isTrue();
        assertThat(client.awaitSnapshot("AAPL", Duration.ofMillis(30))).isNull();
        assertThat(client.expectedInbound()).isEqualTo(2);
    }

    @Test
    void aSequenceResetMovesTheExpectedNumberOn() {
        venue.sendRaw("35=4|34=2|123=Y|36=9|");
        venue.sendRaw("35=4|34=9|36=11|");

        assertThat(Poller.awaitCondition(() -> client.expectedInbound() == 11, 5_000)).isTrue();
        assertThat(client.gapFills()).isEqualTo(1);
    }

    @Test
    void aTestRequestIsAnswered() {
        venue.send("35=1|112=PING|");
        assertThat(venue.awaitInbound("0", WAIT).getString(FixTags.TEST_REQ_ID)).isEqualTo("PING");

        venue.send("35=1|");
        assertThat(venue.awaitInbound("0", WAIT).isSetField(FixTags.TEST_REQ_ID)).isFalse();
    }

    @Test
    void theVenuesResendRequestIsGapFilledToTheNextNumber() {
        client.subscribe("AAPL");
        venue.awaitInbound("V", WAIT);

        venue.send("35=2|7=1|16=0|");

        FixView gapFill = venue.awaitInbound("4", WAIT);
        assertThat(gapFill.getInt(34)).isEqualTo(1);
        assertThat(gapFill.getString(43)).isEqualTo("Y");
        assertThat(gapFill.getString(123)).isEqualTo("Y");
        assertThat(gapFill.getInt(36)).isEqualTo(3);
    }

    @Test
    void aSecondConnectContinuesTheNumbers() {
        client.close();

        assertThat(client.connect(venue.host(), venue.port(), false, WAIT)).isTrue();

        FixView logon = venue.awaitInbound("A", WAIT);
        assertThat(logon.getInt(34)).isEqualTo(2);
        assertThat(logon.isSetField(141) && "Y".equals(logon.getString(141))).isFalse();
    }

    @Test
    void logoutSendsALogout() {
        client.logout();

        assertThat(venue.awaitInbound("5", WAIT).msgType()).isEqualTo("5");
        assertThat(client.connected()).isFalse();
        client.logout();
    }

    @Test
    void aLogonNotAnsweredInTimeFails() {
        venue.answerLogon(false);
        client.close();

        assertThat(client.connect(venue.host(), venue.port(), false, Duration.ofMillis(200))).isFalse();
        assertThat(client.connected()).isFalse();
    }

    @Test
    void connectingWhereNoVenueListensFails() {
        int port = venue.port();
        venue.close();
        client.close();

        assertThat(client.connect(venue.host(), port, false, WAIT)).isFalse();
    }

    @Test
    void aDroppedConnectionIsSeen() {
        venue.dropConnection();

        assertThat(Poller.awaitCondition(() -> !client.connected(), 5_000)).isTrue();
    }
}
