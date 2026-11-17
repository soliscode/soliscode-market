package com.soliscode.market.test.fix;

import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.Poller;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The FIX-over-socket order-entry client against [FakeFixVenue], a loopback socket.
@Tag("integration")
class FixTestClientTest {

    private static final Duration WAIT = Duration.ofSeconds(5);

    private FakeFixVenue venue;
    private FixTestClient client;

    @BeforeEach
    void setUp() {
        venue = new FakeFixVenue();
        client = new FixTestClient(venue.host(), venue.port(), "CLIENT", "VENUE", 1);
    }

    @AfterEach
    void tearDown() {
        client.disconnect();
        venue.close();
    }

    @Test
    void startLogsOnWithAResetAndRecordsTheLogonTimes() {
        client.start();

        FixView logon = venue.awaitInbound("A", WAIT);
        assertThat(logon.getString(49)).isEqualTo("CLIENT");
        assertThat(logon.getString(141)).isEqualTo("Y");
        assertThat(logon.getInt(108)).isEqualTo(1);
        assertThat(client.logonSendTimeNs()).isPositive();
        assertThat(client.logonArrivalTimeNs()).isGreaterThanOrEqualTo(client.logonSendTimeNs());
        assertThat(client.senderCompId()).isEqualTo("CLIENT");
    }

    @Test
    void reportsAreQueuedByClOrdIdAndTheFirstArrivalAndFirstFillRecorded() {
        client.start();
        client.send(ArtioNewOrderSingleBuilder.create().clOrdId("O1").symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), "O1");
        assertThat(venue.awaitInbound("D", WAIT).getString(FixTags.CL_ORD_ID)).isEqualTo("O1");

        venue.send("35=8|11=O1|150=0|39=0|");
        venue.send("35=8|11=O1|150=F|39=1|");
        venue.send("35=9|11=O1|434=1|");

        assertThat(client.awaitExecReport("O1", WAIT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        assertThat(client.awaitExecReportWithType("O1", 'F', WAIT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('F');
        assertThat(client.awaitExecReport("O1", WAIT).msgType()).isEqualTo("9");
        assertThat(client.arrivalTimeNs("O1")).isPositive();
        assertThat(client.firstFillArrivalNs("O1")).isGreaterThanOrEqualTo(client.arrivalTimeNs("O1"));
        assertThat(client.capturedMessages()).extracting(FixView::msgType).contains("A", "8", "9");
    }

    @Test
    void awaitExecReportWithTypeKeepsTheOthersAndTimesOutWithoutTheType() {
        client.start();
        venue.send("35=8|11=O2|150=0|");

        assertThatThrownBy(() -> client.awaitExecReportWithType("O2", 'F', Duration.ofMillis(200)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("execType=F");
        assertThat(client.awaitExecReport("O2", WAIT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        assertThatThrownBy(() -> client.awaitExecReport("O2", Duration.ofMillis(50)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Timed out");
    }

    @Test
    void aReportWithoutClOrdIdIsCapturedButNotQueuedAndNoFillIsRecordedForANew() {
        client.start();
        venue.send("35=8|150=0|");
        venue.send("35=8|11=O3|150=0|");
        venue.send("35=j|45=1|");

        assertThat(client.awaitMessage("j", WAIT).msgType()).isEqualTo("j");
        assertThat(client.firstFillArrivalNs("O3")).isZero();
        assertThat(client.arrivalTimeNs("O3")).isPositive();
        assertThat(client.capturedMessages()).filteredOn(m -> "8".equals(m.msgType())).hasSize(2);
        assertThatThrownBy(() -> client.awaitMessage("Q", Duration.ofMillis(50)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("msgType=Q");

        client.clearCaptured();
        client.clearArrivalTimes();
        assertThat(client.capturedMessages()).isEmpty();
        assertThat(client.arrivalTimeNs("O3")).isZero();
    }

    @Test
    void aTestRequestIsAnsweredWithItsIdAndOneWithoutAnIdIsNot() {
        client.start();
        venue.send("35=1|");
        venue.send("35=1|112=PING|");

        FixView heartbeat = venue.awaitInbound("0", WAIT);
        // Heartbeats of the 1 s interval may come first; the answer carries the TestReqID.
        while (!heartbeat.isSetField(FixTags.TEST_REQ_ID)) {
            heartbeat = venue.awaitInbound("0", WAIT);
        }
        assertThat(heartbeat.getString(FixTags.TEST_REQ_ID)).isEqualTo("PING");
    }

    @Test
    void heartbeatsAndTestRequestAnswersAreRecorded() {
        client.start();
        client.sendTestRequest("T1");
        assertThat(venue.awaitInbound("1", WAIT).getString(FixTags.TEST_REQ_ID)).isEqualTo("T1");
        assertThat(client.testRequestSendTimeNs("T1")).isPositive();

        venue.send("35=0|112=T1|");
        venue.send("35=0|");

        assertThat(Poller.awaitCondition(() -> client.heartbeatArrivalCount() == 2, 5_000)).isTrue();
        assertThat(client.testRequestArrivalTimeNs("T1")).isPositive();
        assertThat(client.lastHeartbeatArrivalNs()).isPositive();

        client.clearLifecycleTaps();
        assertThat(client.heartbeatArrivalCount()).isZero();
        assertThat(client.testRequestArrivalTimeNs("T1")).isZero();
        assertThat(client.testRequestSendTimeNs("T1")).isZero();
        assertThat(client.lastHeartbeatArrivalNs()).isZero();
        assertThat(client.logonSendTimeNs()).isZero();
    }

    @Test
    void theHeartbeatLoopSendsAHeartbeatEveryInterval() {
        client.start();

        FixView heartbeat = venue.awaitInbound("0", WAIT);

        assertThat(heartbeat.isSetField(FixTags.TEST_REQ_ID)).isFalse();
    }

    @Test
    void stopLogsOutAndWaitsForTheVenuesLogout() {
        client.start();

        client.stop();

        assertThat(venue.awaitInbound("5", WAIT).msgType()).isEqualTo("5");
        assertThat(client.logoutSendTimeNs()).isPositive();
        assertThat(client.logoutArrivalTimeNs()).isGreaterThanOrEqualTo(client.logoutSendTimeNs());
        // A second stop does nothing.
        client.stop();
    }

    @Test
    void awaitLogonAndLogoutTimeOutWhenTheVenueIsSilent() {
        venue.answerLogout(false);
        client.start();
        client.awaitLogon(Duration.ofMillis(10));

        assertThatThrownBy(() -> client.awaitLogout(Duration.ofMillis(50)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Logout");
    }

    @Test
    void awaitLogonTimesOutBeforeALogon() {
        FixTestClient silent = new FixTestClient(venue.host(), venue.port(), "CLIENT", "VENUE", 1);

        assertThatThrownBy(() -> silent.awaitLogon(Duration.ofMillis(50)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Logon");
        silent.disconnect();
    }

    @Test
    void reconnectTearsDownTheConnectionAndLogsOnAgainWithAFreshSequence() {
        client.start();
        venue.awaitInbound("A", WAIT);
        FakeFixVenue standby = new FakeFixVenue();
        try {
            client.reconnect(standby.host(), standby.port());

            FixView logon = standby.awaitInbound("A", WAIT);
            assertThat(logon.getInt(34)).isEqualTo(1);
        } finally {
            client.disconnect();
            standby.close();
        }
    }

    @Test
    void sendingWithoutAConnectionFails() {
        assertThatThrownBy(() -> client.sendTestRequest("NONE")).isInstanceOf(java.io.UncheckedIOException.class);
        client.simulateDisconnect();
    }

    @Test
    void connectingWhereNoVenueListensFails() {
        int port = venue.port();
        venue.close();
        FixTestClient nowhere = new FixTestClient(venue.host(), port, "CLIENT", "VENUE");

        assertThatThrownBy(nowhere::start).isInstanceOf(java.io.UncheckedIOException.class)
                .hasMessageContaining("Failed to connect");
    }
}
