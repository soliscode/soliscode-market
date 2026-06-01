package com.soliscode.market.test.fix;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.artiogen.builder.TestRequestEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Verifies the Artio sibling of [com.soliscode.market.test.fix.FixTestClient].
/// Unit-level — no live FIX engine. Uses `deliverInboundForTest` to drive the
/// [uk.co.real_logic.artio.library.SessionHandler#onMessage] callback
/// directly with hand-crafted FIX bytes; mocks [Session] for the send
/// path.
///
/// **T-0131 closure note** — the QFJ-Message-taking `send(Message)` overload
/// was retired with the rest of the QFJ test-support surface; outbound is now
/// Artio-native via `send(Encoder, clOrdId)` only.
@Tag("unit")
class ArtioFixTestClientTest {

    private ArtioFixTestClient client;

    @BeforeEach
    void setUp() {
        client = new ArtioFixTestClient("TEST_SENDER", "TEST_TARGET");
    }

    private static byte[] fix(final String body) {
        return body.replace('|', (char) 0x01).getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    void should_constructWithoutError() {
        assertThat(client).isNotNull();
        assertThat(client.senderCompId()).isEqualTo("TEST_SENDER");
        assertThat(client.sessionId()).isEqualTo("FIX.4.4:TEST_SENDER->TEST_TARGET");
    }

    @Test
    void should_stopWithoutStart_withoutError() {
        client.stop();
    }

    @Test
    void should_routeInboundExecReport_toQueueByClOrdId() {
        client.deliverInboundForTest(fix(
                "8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));

        FixView captured = client.awaitExecReport("ORD-001", Duration.ofMillis(100));
        assertThat(captured.msgType()).isEqualTo("8");
        assertThat(captured.getString(FixTags.CL_ORD_ID)).isEqualTo("ORD-001");
        assertThat(captured.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
    }

    @Test
    void should_captureAllInboundMessages() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=20|35=8|11=ORD-1|150=0|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=20|35=9|11=ORD-2|434=1|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=14|35=0|112=PING|10=000|"));

        List<FixView> messages = client.capturedMessages();
        assertThat(messages).hasSize(3);
        assertThat(messages.get(0).msgType()).isEqualTo("8");
        assertThat(messages.get(1).msgType()).isEqualTo("9");
        assertThat(messages.get(2).msgType()).isEqualTo("0");
    }

    @Test
    void clearCaptured_emptiesTheList() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=20|35=8|11=ORD-1|150=0|10=000|"));
        assertThat(client.capturedMessages()).hasSize(1);

        client.clearCaptured();
        assertThat(client.capturedMessages()).isEmpty();
    }

    @Test
    void should_filterExecType_inAwaitExecReportWithType() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=1|10=000|"));

        FixView fill = client.awaitExecReportWithType("ORD-001", 'F', Duration.ofMillis(100));
        assertThat(fill.getChar(FixTags.EXEC_TYPE)).isEqualTo('F');
        FixView accept = client.awaitExecReport("ORD-001", Duration.ofMillis(100));
        assertThat(accept.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
    }

    @Test
    void awaitOrderCancelReject_returnsFromSameQueue() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=9|11=ORD-001|434=99|10=000|"));

        FixView reject = client.awaitOrderCancelReject("ORD-001", Duration.ofMillis(100));
        assertThat(reject.msgType()).isEqualTo("9");
        assertThat(reject.getInt(434)).isEqualTo(99);
    }

    @Test
    void awaitReports_collectsExactCount() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=1|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=2|10=000|"));

        List<FixView> reports = client.awaitReports("ORD-001", 3, Duration.ofMillis(200));
        assertThat(reports).hasSize(3);
        assertThat(reports.get(0).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        assertThat(reports.get(1).getChar(FixTags.EXEC_TYPE)).isEqualTo('F');
        assertThat(reports.get(2).getChar(FixTags.EXEC_TYPE)).isEqualTo('F');
    }

    @Test
    void should_recordArrivalTimeNs_onFirstExecReport() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));

        Long firstNs = client.arrivalTimeNs("ORD-001");
        assertThat(firstNs).isNotNull();
        assertThat(firstNs).isGreaterThan(0L);

        Long beforeSecond = firstNs;
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=1|10=000|"));
        assertThat(client.arrivalTimeNs("ORD-001")).isEqualTo(beforeSecond);
    }

    @Test
    void should_recordFirstFillArrivalNs_onlyOnExecTypeF() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));
        assertThat(client.firstFillArrivalNs("ORD-001")).isNull();

        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=1|10=000|"));
        Long fillNs = client.firstFillArrivalNs("ORD-001");
        assertThat(fillNs).isNotNull();
    }

    @Test
    void should_recordTestRequestArrival_onHeartbeatWithTestReqId() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=14|35=0|112=PING-1|10=000|"));

        assertThat(client.testRequestArrivalTimeNs("PING-1")).isNotNull();
        assertThat(client.lastHeartbeatArrivalNs()).isNotNull();
        assertThat(client.heartbeatArrivalCount()).isEqualTo(1);
    }

    @Test
    void heartbeatRing_caps_at32() {
        for (int i = 0; i < 40; i++) {
            client.deliverInboundForTest(fix("8=FIX.4.4|9=14|35=0|112=PING-" + i + "|10=000|"));
        }
        assertThat(client.heartbeatArrivalCount()).isEqualTo(32);
    }

    @Test
    void clearArrivalTimes_resetsBothMaps() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=1|10=000|"));
        assertThat(client.arrivalTimeNs("ORD-001")).isNotNull();
        assertThat(client.firstFillArrivalNs("ORD-001")).isNotNull();

        client.clearArrivalTimes();

        assertThat(client.arrivalTimeNs("ORD-001")).isNull();
        assertThat(client.firstFillArrivalNs("ORD-001")).isNull();
    }

    @Test
    void clearLifecycleTaps_resetsHeartbeatAndTestRequestState() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=14|35=0|112=PING-1|10=000|"));
        assertThat(client.heartbeatArrivalCount()).isEqualTo(1);

        client.clearLifecycleTaps();
        assertThat(client.heartbeatArrivalCount()).isZero();
        assertThat(client.testRequestArrivalTimeNs("PING-1")).isNull();
    }

    @Test
    void awaitExecReport_timesOut_whenNoMessageArrives() {
        assertThatThrownBy(() -> client.awaitExecReport("NO-SUCH", Duration.ofMillis(50)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Timed out");
    }

    @Test
    void awaitMessageOrNull_returnsNullOnTimeout() {
        FixView msg = client.awaitMessageOrNull("AE", Duration.ofMillis(50));
        assertThat(msg).isNull();
    }

    @Test
    void awaitMessage_findsCapturedMessageByMsgType() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=20|35=h|336=SESSION|340=3|10=000|"));
        FixView msg = client.awaitMessage("h", Duration.ofMillis(100));
        assertThat(msg.msgType()).isEqualTo("h");
        assertThat(msg.getString(336)).isEqualTo("SESSION");
    }

    @Test
    void send_encoder_writesToSession_andRegistersCorrelationQueue() {
        Session mockSession = mock(Session.class);
        when(mockSession.trySend(any(Encoder.class))).thenReturn(1L);
        client.setSessionForTest(mockSession);

        TestRequestEncoder req = new TestRequestEncoder();
        req.testReqID("PING-1");
        client.send(req, "ORD-001");

        verify(mockSession).trySend(any(Encoder.class));
        // Inbound ER for the registered ClOrdID lands on the awaitable queue.
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));
        FixView captured = client.awaitExecReport("ORD-001", Duration.ofMillis(100));
        assertThat(captured.getString(FixTags.CL_ORD_ID)).isEqualTo("ORD-001");
    }

    @Test
    void sendTestRequest_capturesSendTimeNs() {
        Session mockSession = mock(Session.class);
        when(mockSession.trySend(any(Encoder.class))).thenReturn(1L);
        client.setSessionForTest(mockSession);

        client.sendTestRequest("PING-1");

        assertThat(client.testRequestSendTimeNs("PING-1")).isNotNull();
    }

    @Test
    void returnsImmutableCapturedList() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=20|35=8|11=ORD-1|150=0|10=000|"));

        List<FixView> snapshot = client.capturedMessages();
        client.deliverInboundForTest(fix("8=FIX.4.4|9=20|35=8|11=ORD-2|150=0|10=000|"));

        assertThat(snapshot).hasSize(1);
        assertThat(client.capturedMessages()).hasSize(2);

        assertThatThrownBy(() -> snapshot.add(new ArtioFixView(fix("8=FIX.4.4|9=4|35=0|10=000|"))))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
