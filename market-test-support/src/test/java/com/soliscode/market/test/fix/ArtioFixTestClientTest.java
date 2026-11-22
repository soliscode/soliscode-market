/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("should construct without error")
    void shouldConstructWithoutError() {
        assertThat(client).isNotNull();
        assertThat(client.senderCompId()).isEqualTo("TEST_SENDER");
        assertThat(client.sessionId()).isEqualTo("FIX.4.4:TEST_SENDER->TEST_TARGET");
    }

    @Test
    @DisplayName("should stop without start without error")
    void shouldStopWithoutStartWithoutError() {
        client.stop();
    }

    @Test
    @DisplayName("should route inbound exec report to queue by cl ord id")
    void shouldRouteInboundExecReportToQueueByClOrdId() {
        client.deliverInboundForTest(fix(
                "8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));

        FixView captured = client.awaitExecReport("ORD-001", Duration.ofMillis(100));
        assertThat(captured.msgType()).isEqualTo("8");
        assertThat(captured.getString(FixTags.CL_ORD_ID)).isEqualTo("ORD-001");
        assertThat(captured.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
    }

    @Test
    @DisplayName("should capture all inbound messages")
    void shouldCaptureAllInboundMessages() {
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
    @DisplayName("clear captured empties the list")
    void clearCapturedEmptiesTheList() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=20|35=8|11=ORD-1|150=0|10=000|"));
        assertThat(client.capturedMessages()).hasSize(1);

        client.clearCaptured();
        assertThat(client.capturedMessages()).isEmpty();
    }

    @Test
    @DisplayName("should filter exec type in await exec report with type")
    void shouldFilterExecTypeInAwaitExecReportWithType() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=1|10=000|"));

        FixView fill = client.awaitExecReportWithType("ORD-001", 'F', Duration.ofMillis(100));
        assertThat(fill.getChar(FixTags.EXEC_TYPE)).isEqualTo('F');
        FixView accept = client.awaitExecReport("ORD-001", Duration.ofMillis(100));
        assertThat(accept.getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
    }

    @Test
    @DisplayName("await order cancel reject returns from same queue")
    void awaitOrderCancelRejectReturnsFromSameQueue() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=9|11=ORD-001|434=99|10=000|"));

        FixView reject = client.awaitOrderCancelReject("ORD-001", Duration.ofMillis(100));
        assertThat(reject.msgType()).isEqualTo("9");
        assertThat(reject.getInt(434)).isEqualTo(99);
    }

    @Test
    @DisplayName("await reports collects exact count")
    void awaitReportsCollectsExactCount() {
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
    @DisplayName("should record arrival time ns on first exec report")
    void shouldRecordArrivalTimeNsOnFirstExecReport() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));

        Long firstNs = client.arrivalTimeNs("ORD-001");
        assertThat(firstNs).isNotNull();
        assertThat(firstNs).isGreaterThan(0L);

        Long beforeSecond = firstNs;
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=1|10=000|"));
        assertThat(client.arrivalTimeNs("ORD-001")).isEqualTo(beforeSecond);
    }

    @Test
    @DisplayName("should record first fill arrival ns only on exec type f")
    void shouldRecordFirstFillArrivalNsOnlyOnExecTypeF() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=0|39=0|10=000|"));
        assertThat(client.firstFillArrivalNs("ORD-001")).isNull();

        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=1|10=000|"));
        Long fillNs = client.firstFillArrivalNs("ORD-001");
        assertThat(fillNs).isNotNull();
    }

    @Test
    @DisplayName("should record test request arrival on heartbeat with test req id")
    void shouldRecordTestRequestArrivalOnHeartbeatWithTestReqId() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=14|35=0|112=PING-1|10=000|"));

        assertThat(client.testRequestArrivalTimeNs("PING-1")).isNotNull();
        assertThat(client.lastHeartbeatArrivalNs()).isNotNull();
        assertThat(client.heartbeatArrivalCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("heartbeat ring caps at 32")
    void heartbeatRingCapsAt32() {
        for (int i = 0; i < 40; i++) {
            client.deliverInboundForTest(fix("8=FIX.4.4|9=14|35=0|112=PING-" + i + "|10=000|"));
        }
        assertThat(client.heartbeatArrivalCount()).isEqualTo(32);
    }

    @Test
    @DisplayName("clear arrival times resets both maps")
    void clearArrivalTimesResetsBothMaps() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|11=ORD-001|150=F|39=1|10=000|"));
        assertThat(client.arrivalTimeNs("ORD-001")).isNotNull();
        assertThat(client.firstFillArrivalNs("ORD-001")).isNotNull();

        client.clearArrivalTimes();

        assertThat(client.arrivalTimeNs("ORD-001")).isNull();
        assertThat(client.firstFillArrivalNs("ORD-001")).isNull();
    }

    @Test
    @DisplayName("clear lifecycle taps resets heartbeat and test request state")
    void clearLifecycleTapsResetsHeartbeatAndTestRequestState() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=14|35=0|112=PING-1|10=000|"));
        assertThat(client.heartbeatArrivalCount()).isEqualTo(1);

        client.clearLifecycleTaps();
        assertThat(client.heartbeatArrivalCount()).isZero();
        assertThat(client.testRequestArrivalTimeNs("PING-1")).isNull();
    }

    @Test
    @DisplayName("await exec report times out when no message arrives")
    void awaitExecReportTimesOutWhenNoMessageArrives() {
        assertThatThrownBy(() -> client.awaitExecReport("NO-SUCH", Duration.ofMillis(50)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Timed out");
    }

    @Test
    @DisplayName("await message or null returns null on timeout")
    void awaitMessageOrNullReturnsNullOnTimeout() {
        FixView msg = client.awaitMessageOrNull("AE", Duration.ofMillis(50));
        assertThat(msg).isNull();
    }

    @Test
    @DisplayName("await message finds captured message by msg type")
    void awaitMessageFindsCapturedMessageByMsgType() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=20|35=h|336=SESSION|340=3|10=000|"));
        FixView msg = client.awaitMessage("h", Duration.ofMillis(100));
        assertThat(msg.msgType()).isEqualTo("h");
        assertThat(msg.getString(336)).isEqualTo("SESSION");
    }

    @Test
    @DisplayName("send encoder writes to session and registers correlation queue")
    void sendEncoderWritesToSessionAndRegistersCorrelationQueue() {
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
    @DisplayName("send test request captures send time ns")
    void sendTestRequestCapturesSendTimeNs() {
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

    @Test
    void awaitPresentedQuoteIdFindsTheQuoteOnTheRfqAtThePriceGiven() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=S|131=OTHER|117=Q0|132=99|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=S|131=RFQ1|117=Q1|132=99.5|133=100.5|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=S|131=RFQ1|117=Q2|133=101|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=8|131=RFQ1|117=Q3|10=000|"));

        assertThat(client.awaitPresentedQuoteId("RFQ1", null, Duration.ofMillis(100))).isEqualTo("Q1");
        assertThat(client.awaitPresentedQuoteId("RFQ1", "99.50", Duration.ofMillis(100))).isEqualTo("Q1");
        assertThat(client.awaitPresentedQuoteId("RFQ1", "100.5", Duration.ofMillis(100))).isEqualTo("Q1");
        assertThat(client.awaitPresentedQuoteId("RFQ1", "101", Duration.ofMillis(100))).isEqualTo("Q2");
        assertThatThrownBy(() -> client.awaitPresentedQuoteId("RFQ1", "98", Duration.ofMillis(50)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("on RFQ1 at 98");
        assertThatThrownBy(() -> client.awaitPresentedQuoteId("RFQ9", null, Duration.ofMillis(50)))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining(" at ");
    }

    @Test
    void awaitQuoteStatusFindsTheReportWithTheStatusOnTheRfq() {
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=AI|131=RFQ1|297=0|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=AI|297=9|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=AI|131=RFQ2|297=17|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=S|131=RFQ1|297=17|117=Q|10=000|"));
        client.deliverInboundForTest(fix("8=FIX.4.4|9=40|35=AI|131=RFQ1|297=17|10=000|"));

        FixView report = client.awaitQuoteStatus("RFQ1", "17", Duration.ofMillis(100));
        assertThat(report.msgType()).isEqualTo("AI");
        assertThat(report.getString(131)).isEqualTo("RFQ1");
        assertThatThrownBy(() -> client.awaitQuoteStatus("RFQ1", "9", Duration.ofMillis(50)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("QuoteStatus 9 on RFQ1");
    }
}
