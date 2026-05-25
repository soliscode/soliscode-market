package com.soliscode.market.test.fix;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.ExecType;
import quickfix.field.MsgType;
import quickfix.field.TestReqID;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Verifies the Artio sibling of [FixTestClient]. Mirrors the QFJ-side
/// [FixTestClientTest] testing pattern — unit-level, no live FIX
/// engine. Uses `deliverInboundForTest` to drive the
/// [uk.co.real_logic.artio.library.SessionHandler#onMessage] callback
/// directly with hand-crafted FIX bytes; mocks [Session] for the send
/// path.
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
        // Calling stop on an unstarted client must not throw.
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
        // Two ERs for the same ClOrdID — one Accept (0), one Fill (F).
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=1|10=000|"));

        FixView fill = client.awaitExecReportWithType("ORD-001", 'F', Duration.ofMillis(100));
        assertThat(fill.getChar(FixTags.EXEC_TYPE)).isEqualTo('F');
        // The non-matching '0' ER was re-queued so a subsequent await sees it.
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
        // Pre-deliver 3 ERs, then await for 3.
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

        // Subsequent ER for same ClOrdID does NOT overwrite the first-arrival tap.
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
    void send_writesToSession_andRegistersCorrelationQueue() {
        Session mockSession = mock(Session.class);
        when(mockSession.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong()))
                .thenReturn(1L);
        client.setSessionForTest(mockSession);

        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "D");
        msg.setString(ClOrdID.FIELD, "ORD-001");

        client.send(msg);

        ArgumentCaptor<Long> messageTypeCaptor = ArgumentCaptor.forClass(Long.class);
        verify(mockSession).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(),
                messageTypeCaptor.capture());
        // 'D' = 0x44 = 68 — single-char MsgType packs into low byte.
        assertThat(messageTypeCaptor.getValue()).isEqualTo((long) 'D');
        // Inbound ER for that ClOrdID lands on the registered queue.
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));
        FixView captured = client.awaitExecReport("ORD-001", Duration.ofMillis(100));
        assertThat(captured.getString(FixTags.CL_ORD_ID)).isEqualTo("ORD-001");
    }

    @Test
    void send_throwsWhenSessionNotInitialised() {
        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "D");
        assertThatThrownBy(() -> client.send(msg))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("session not initialised");
    }

    @Test
    void sendTestRequest_capturesSendTimeNs() {
        Session mockSession = mock(Session.class);
        when(mockSession.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong()))
                .thenReturn(1L);
        client.setSessionForTest(mockSession);

        client.sendTestRequest("PING-1");

        assertThat(client.testRequestSendTimeNs("PING-1")).isNotNull();
    }

    @Test
    void packMessageType_singleChar_packsToLowByte() {
        assertThat(ArtioFixTestClient.packMessageType("D")).isEqualTo(0x44L);
        assertThat(ArtioFixTestClient.packMessageType("8")).isEqualTo(0x38L);
    }

    @Test
    void packMessageType_twoChar_packsLittleEndian() {
        // 'A' = 0x41, 'B' = 0x42 ⇒ low byte 0x41, high byte 0x42 ⇒ 0x4241
        assertThat(ArtioFixTestClient.packMessageType("AB")).isEqualTo(0x4241L);
        assertThat(ArtioFixTestClient.packMessageType("AE")).isEqualTo(0x4541L);
    }

    @Test
    void should_ignoreClOrdId_inExceptionFlow_butStillSend() {
        // Send a Message without ClOrdID — must not throw, no queue registered.
        Session mockSession = mock(Session.class);
        when(mockSession.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong()))
                .thenReturn(1L);
        client.setSessionForTest(mockSession);

        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "1");
        msg.setString(TestReqID.FIELD, "PING-1");

        client.send(msg);

        verify(mockSession).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());
    }

    @Test
    void returnsImmutableCapturedList() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=20|35=8|11=ORD-1|150=0|10=000|"));

        List<FixView> snapshot = client.capturedMessages();
        // Adding another inbound after snapshot must not appear in the snapshot.
        client.deliverInboundForTest(fix("8=FIX.4.4|9=20|35=8|11=ORD-2|150=0|10=000|"));

        assertThat(snapshot).hasSize(1);
        assertThat(client.capturedMessages()).hasSize(2);

        // Snapshot is immutable.
        assertThatThrownBy(() -> snapshot.add(new ArtioFixView(fix("8=FIX.4.4|9=4|35=0|10=000|"))))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void executionReport_filterByExecType_unusedExecTypeRecord() {
        // Suppress unused-import warning for ExecType when this test imports the type.
        @SuppressWarnings("unused")
        char execType = ExecType.NEW;
        assertThat(execType).isEqualTo('0');
    }
}
