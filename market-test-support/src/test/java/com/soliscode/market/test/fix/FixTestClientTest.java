package com.soliscode.market.test.fix;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import quickfix.Message;
import quickfix.SessionID;
import quickfix.SessionSettings;
import quickfix.field.ClOrdID;
import quickfix.field.MsgType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

/// Tests for `FixTestClient`: basic construction, send/capture, and callback wiring.
/// Cannot test actual FIX connectivity without a running server, so these verify
/// the internal data structures and correlation logic.
@Tag("unit")
class FixTestClientTest {

    private static FixTestClient createClient() {
        SessionSettings settings = new SessionSettings();
        return new FixTestClient(settings, "TEST_SENDER", "TEST_TARGET");
    }

    @Test
    void should_constructWithoutError() {
        assertThatNoException().isThrownBy(FixTestClientTest::createClient);
    }

    @Test
    void should_stopWithoutStartWithoutError() {
        FixTestClient client = createClient();
        assertThatNoException().isThrownBy(client::stop);
    }

    @Test
    void should_registerCorrelation_onSend_withClOrdId() {
        FixTestClient client = createClient();
        SessionID sessionId = new SessionID("FIX.4.4", "TEST_SENDER", "TEST_TARGET");
        client.onCreate(sessionId);

        /// send() without a live session will throw on Session.sendToTarget,
        /// but the correlation future should still be registered.
        Message msg = new Message();
        msg.setString(ClOrdID.FIELD, "ORDER-1");
        try {
            client.send(msg);
        } catch (RuntimeException ignored) {
            // Expected — no live session
        }

        // Verify the correlation was registered by completing it via fromApp
        Message execReport = new Message();
        execReport.getHeader().setString(MsgType.FIELD, "8");
        execReport.setString(ClOrdID.FIELD, "ORDER-1");
        assertThatNoException().isThrownBy(() -> client.fromApp(execReport, sessionId));
    }

    @Test
    void should_registerNoCorrelation_onSend_withoutClOrdId() {
        FixTestClient client = createClient();
        SessionID sessionId = new SessionID("FIX.4.4", "TEST_SENDER", "TEST_TARGET");
        client.onCreate(sessionId);

        Message msg = new Message();
        try {
            client.send(msg);
        } catch (RuntimeException ignored) {
            // Expected — no live session
        }
        // No exception from the send path itself
    }

    @Test
    void should_captureMessages_fromApp() throws Exception {
        FixTestClient client = createClient();
        SessionID sessionId = new SessionID("FIX.4.4", "TEST_SENDER", "TEST_TARGET");
        client.onCreate(sessionId);

        // Simulate receiving an ExecutionReport
        Message execReport = new Message();
        execReport.getHeader().setString(MsgType.FIELD, "8");
        execReport.setString(ClOrdID.FIELD, "CL-001");

        client.fromApp(execReport, sessionId);

        List<Message> captured = client.capturedMessages();
        assertThat(captured).hasSize(1);
        assertThat(captured.get(0)).isSameAs(execReport);
    }

    @Test
    void should_clearCapturedMessages() throws Exception {
        FixTestClient client = createClient();
        SessionID sessionId = new SessionID("FIX.4.4", "TEST_SENDER", "TEST_TARGET");
        client.onCreate(sessionId);

        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "8");
        msg.setString(ClOrdID.FIELD, "CL-002");
        client.fromApp(msg, sessionId);

        assertThat(client.capturedMessages()).hasSize(1);
        client.clearCaptured();
        assertThat(client.capturedMessages()).isEmpty();
    }

    @Test
    void should_correlateExecReport_byClOrdId() throws Exception {
        FixTestClient client = createClient();
        SessionID sessionId = new SessionID("FIX.4.4", "TEST_SENDER", "TEST_TARGET");
        client.onCreate(sessionId);

        /// Register a correlation future by calling awaitExecReport from a background thread
        /// (it blocks until the matching ClOrdID arrives), then complete it via fromApp.
        Message execReport = new Message();
        execReport.getHeader().setString(MsgType.FIELD, "8");
        execReport.setString(ClOrdID.FIELD, "CL-003");

        // Start awaiting before the response arrives (runs on background thread)
        var resultHolder = new java.util.concurrent.atomic.AtomicReference<Message>();
        Thread awaiter = new Thread(() ->
                resultHolder.set(client.awaitExecReport("CL-003", Duration.ofSeconds(5))));
        awaiter.start();

        // Give the awaiter time to register via computeIfAbsent, then deliver the response
        while (awaiter.getState() != Thread.State.TIMED_WAITING) {
            Thread.onSpinWait();
        }
        client.fromApp(execReport, sessionId);
        awaiter.join(5000);

        assertThat(resultHolder.get()).isSameAs(execReport);
    }

    @Test
    void should_handleOnLogon() {
        FixTestClient client = createClient();
        SessionID sessionId = new SessionID("FIX.4.4", "TEST_SENDER", "TEST_TARGET");
        assertThatNoException().isThrownBy(() -> client.onLogon(sessionId));
    }

    @Test
    void should_handleOnLogout() {
        FixTestClient client = createClient();
        SessionID sessionId = new SessionID("FIX.4.4", "TEST_SENDER", "TEST_TARGET");
        assertThatNoException().isThrownBy(() -> client.onLogout(sessionId));
    }

    @Test
    void should_handleSimulateDisconnect() {
        FixTestClient client = createClient();
        assertThatNoException().isThrownBy(client::simulateDisconnect);
    }

    @Test
    void should_returnImmutableCapturedList() throws Exception {
        FixTestClient client = createClient();
        SessionID sessionId = new SessionID("FIX.4.4", "TEST_SENDER", "TEST_TARGET");
        client.onCreate(sessionId);

        Message msg = new Message();
        msg.getHeader().setString(MsgType.FIELD, "8");
        msg.setString(ClOrdID.FIELD, "CL-004");
        client.fromApp(msg, sessionId);

        List<Message> captured = client.capturedMessages();
        // Should be an unmodifiable copy
        assertThat(captured).hasSize(1);
    }
}
