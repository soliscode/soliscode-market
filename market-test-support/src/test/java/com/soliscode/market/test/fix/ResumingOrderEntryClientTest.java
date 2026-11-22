/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.Poller;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// The resuming order-entry client against [FakeFixVenue], a loopback socket: how it follows the
/// venue's sequence numbers and answers its resend requests.
@Tag("integration")
class ResumingOrderEntryClientTest {

    private static final Duration WAIT = Duration.ofSeconds(5);

    private FakeFixVenue venue;
    private ResumingOrderEntryClient client;

    @BeforeEach
    void setUp() {
        venue = new FakeFixVenue();
        client = new ResumingOrderEntryClient("CLIENT", "VENUE");
        assertThat(client.connect(venue.host(), venue.port(), true, WAIT)).isTrue();
        venue.awaitInbound("A", WAIT);
    }

    @AfterEach
    void tearDown() {
        client.close();
        venue.close();
    }

    @Test
    void theFirstConnectLogsOnWithAResetAndFollowsTheVenuesLogon() {
        assertThat(client.isConnected()).isTrue();
        assertThat(client.connected()).isTrue();
        assertThat(client.logons()).isEqualTo(1);
        assertThat(client.lastLogonSeqNum()).isEqualTo(1);
        assertThat(client.expectedInbound()).isEqualTo(2);
        assertThat(client.nextOutbound()).isEqualTo(2);
    }

    @Test
    void reportsAreKeptWithTheirFlagsAndAnUnmarkedRepeatIsFound() {
        venue.send("35=8|17=E1|11=O1|150=0|");
        venue.sendRaw("35=8|34=2|43=Y|17=E1|11=O1|150=0|");
        venue.sendRaw("35=8|34=3|97=Y|17=E1|11=O1|150=0|");
        venue.nextSeqNum(4);
        venue.send("35=8|17=E1|11=O1|150=0|");
        venue.send("35=8|");

        assertThat(Poller.awaitCondition(() -> client.executionReports().size() == 5, 5_000)).isTrue();
        ResumingOrderEntryClient.Report first = client.awaitReport("O1", '0', WAIT);
        assertThat(first).isNotNull();
        assertThat(first.execId()).isEqualTo("E1");
        assertThat(first.marked()).isFalse();
        assertThat(client.reportsOf("O1")).extracting(ResumingOrderEntryClient.Report::marked)
                .containsExactly(false, true, true, false);
        assertThat(client.reportsOf("")).singleElement()
                .satisfies(r -> assertThat(r.execType()).isEqualTo('?'));
        assertThat(client.unmarkedRepeats()).containsExactly("E1");
        assertThat(client.awaitReport("O1", 'F', Duration.ofMillis(30))).isNull();
        assertThat(client.messages()).extracting(ResumingOrderEntryClient.Message::msgType)
                .containsOnly("8");
    }

    @Test
    void aMessageBeyondTheNextExpectedOneAsksForTheGap() {
        venue.nextSeqNum(5);
        venue.send("35=j|45=1|");

        FixView resend = venue.awaitInbound("2", WAIT);
        assertThat(resend.getInt(7)).isEqualTo(2);
        assertThat(resend.getInt(16)).isZero();
        assertThat(client.resendRequests()).isEqualTo(1);
        assertThat(client.expectedInbound()).isEqualTo(6);
        ResumingOrderEntryClient.Message message = client.awaitMessage(m -> "j".equals(m.msgType()), WAIT);
        assertThat(message).isNotNull();
        assertThat(message.seqNum()).isEqualTo(5);
        assertThat(client.awaitMessage(m -> "Z".equals(m.msgType()), Duration.ofMillis(30))).isNull();
    }

    @Test
    void aMessageBelowTheExpectedOneIsASequenceErrorUnlessMarked() {
        venue.sendRaw("35=j|34=1|45=1|");
        venue.sendRaw("35=j|34=1|43=Y|45=2|");
        // A marked message beyond the expected number is taken as it is.
        venue.sendRaw("35=j|34=9|43=Y|45=3|");

        assertThat(Poller.awaitCondition(() -> client.messages().size() == 2, 5_000)).isTrue();
        assertThat(client.sequenceErrors()).isEqualTo(1);
        assertThat(client.messages()).extracting(ResumingOrderEntryClient.Message::possDup)
                .containsExactly(true, true);
        assertThat(client.resendRequests()).isZero();
        assertThat(client.expectedInbound()).isEqualTo(2);
    }

    @Test
    void aSequenceResetMovesTheExpectedNumberOnButNeverBack() {
        venue.sendRaw("35=4|34=2|123=Y|36=10|");
        venue.sendRaw("35=4|34=10|36=4|");

        assertThat(Poller.awaitCondition(() -> client.gapFills() == 1, 5_000)).isTrue();
        venue.sendRaw("35=4|34=10|36=12|");
        assertThat(Poller.awaitCondition(() -> client.expectedInbound() == 12, 5_000)).isTrue();
        assertThat(client.gapFills()).isEqualTo(1);
    }

    @Test
    void aTestRequestIsAnsweredWithItsId() {
        venue.send("35=1|112=PING|");
        assertThat(venue.awaitInbound("0", WAIT).getString(FixTags.TEST_REQ_ID)).isEqualTo("PING");

        venue.send("35=1|");
        assertThat(venue.awaitInbound("0", WAIT).isSetField(FixTags.TEST_REQ_ID)).isFalse();
    }

    @Test
    void theVenuesResendRequestIsAnsweredWithTheApplicationMessagesAgainAndTheRestGapFilled() {
        client.send(ArtioNewOrderSingleBuilder.create().clOrdId("O1").symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("1").build());
        FixView order = venue.awaitInbound("D", WAIT);
        assertThat(order.getInt(34)).isEqualTo(2);

        venue.send("35=2|7=1|16=0|");

        FixView gapFill = venue.awaitInbound("4", WAIT);
        assertThat(gapFill.getInt(34)).isEqualTo(1);
        assertThat(gapFill.getString(123)).isEqualTo("Y");
        assertThat(gapFill.getInt(36)).isEqualTo(2);
        FixView again = venue.awaitInbound("D", WAIT);
        assertThat(again.getInt(34)).isEqualTo(2);
        assertThat(again.getString(43)).isEqualTo("Y");
        assertThat(again.isSetField(122)).isTrue();
        assertThat(client.venueResendRequests()).isEqualTo(1);
    }

    @Test
    void numbersWrittenAfterTheLastKeptMessageAreGapFilledToTheEnd() {
        client.send(ArtioNewOrderSingleBuilder.create().clOrdId("O1").symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("1").build());
        venue.awaitInbound("D", WAIT);
        client.close();
        // The second Logon takes number 3, and is not kept.
        assertThat(client.connect(venue.host(), venue.port(), false, WAIT)).isTrue();
        assertThat(venue.awaitInbound("A", WAIT).getInt(34)).isEqualTo(3);

        venue.send("35=2|7=2|16=0|");

        FixView order = venue.awaitInbound("D", WAIT);
        assertThat(order.getInt(34)).isEqualTo(2);
        assertThat(order.getString(43)).isEqualTo("Y");
        FixView gapFill = venue.awaitInbound("4", WAIT);
        assertThat(gapFill.getInt(34)).isEqualTo(3);
        assertThat(gapFill.getInt(36)).isEqualTo(4);
    }

    @Test
    void messagesAreKeptUntilTheWriteDelayHasPassedAfterTheLogon() {
        client.close();
        client.writeDelay(Duration.ofMillis(300));
        client.receiveBufferBytes(64 * 1024);
        assertThat(client.connect(venue.host(), venue.port(), false, WAIT)).isTrue();
        long logonAt = System.nanoTime();

        client.send(ArtioNewOrderSingleBuilder.create().clOrdId("O2").symbol("AAPL").side('1').orderType('2')
                .quantity("1").price("1").build());
        venue.awaitInbound("D", WAIT);

        assertThat(System.nanoTime() - logonAt).isGreaterThanOrEqualTo(Duration.ofMillis(250).toNanos());
    }

    @Test
    void whileReadingIsStoppedNothingIsTakenFromTheConnection() {
        client.stopReading();
        // The reader takes what it is reading now, then stops before its next read.
        venue.send("35=0|");
        assertThat(Poller.awaitCondition(() -> client.expectedInbound() == 3, 5_000)).isTrue();
        venue.send("35=8|17=E1|11=O1|150=0|");
        assertThat(client.awaitReport("O1", '0', Duration.ofMillis(200))).isNull();

        client.resumeReading();

        assertThat(client.awaitReport("O1", '0', WAIT)).isNotNull();
    }

    @Test
    void logoutSendsALogoutAndCloses() {
        client.logout();

        assertThat(venue.awaitInbound("5", WAIT).msgType()).isEqualTo("5");
        assertThat(client.isConnected()).isFalse();
        client.logout();
    }

    @Test
    void aLogonNotAnsweredInTimeClosesTheConnection() {
        venue.answerLogon(false);
        client.close();

        assertThat(client.connect(venue.host(), venue.port(), false, Duration.ofMillis(200))).isFalse();
        assertThat(client.isConnected()).isFalse();
    }

    @Test
    void reconnectGivesUpWhenNoVenueListens() {
        int port = venue.port();
        venue.close();
        client.close();
        client.sequenceNumbers(7, 9);

        assertThat(client.reconnect(venue.host(), port, Duration.ofMillis(300))).isFalse();
        assertThat(client.nextOutbound()).isEqualTo(7);
        assertThat(client.expectedInbound()).isEqualTo(9);
    }

    @Test
    void aDroppedConnectionIsSeen() {
        venue.dropConnection();

        assertThat(Poller.awaitCondition(() -> !client.isConnected(), 5_000)).isTrue();
    }
}
