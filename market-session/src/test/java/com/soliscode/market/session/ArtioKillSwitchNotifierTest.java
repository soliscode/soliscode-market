/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.artiogen.builder.TradingSessionStatusEncoder;
import com.soliscode.market.session.artiogen.decoder.TradingSessionStatusDecoder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/// Mirror of [KillSwitchNotifierTest] — verifies the Artio sibling
/// produces the same `TradingSessionStatus (35=h)` shape as the QFJ
/// builder (tag 336 = "SESSION", tag 340 ∈ {3=halted,17=resumed},
/// tag 58 = "Kill switch activated/released — …"). Tests cover
/// activated + released for the absent-session and present-session
/// cases — same four scenarios as the QFJ test.
@Tag("unit")
class ArtioKillSwitchNotifierTest {

    private static final String SESSION_ID = "FIX.4.4:MARKET->CLIENT1";

    @Test
    @DisplayName("notify kill switch activated does not throw when session absent")
    void notifyKillSwitchActivatedDoesNotThrowWhenSessionAbsent() {
        ArtioKillSwitchNotifier notifier =
                new ArtioKillSwitchNotifier(null, (enc, sid) -> false);

        assertDoesNotThrow(() ->
                notifier.notifyKillSwitchActivated(SESSION_ID, "session FIRM1/CLIENT1"));
    }

    @Test
    @DisplayName("notify kill switch released does not throw when session absent")
    void notifyKillSwitchReleasedDoesNotThrowWhenSessionAbsent() {
        ArtioKillSwitchNotifier notifier =
                new ArtioKillSwitchNotifier(null, (enc, sid) -> false);

        assertDoesNotThrow(() ->
                notifier.notifyKillSwitchReleased(SESSION_ID, "session FIRM1/CLIENT1"));
    }

    @Test
    @DisplayName("notify kill switch activated with server session dispatches halted status")
    void notifyKillSwitchActivatedWithServerSessionDispatchesHaltedStatus() {
        CapturingSender capture = new CapturingSender();
        ArtioKillSwitchNotifier notifier = new ArtioKillSwitchNotifier(SESSION_ID, capture);

        notifier.notifyKillSwitchActivated(SESSION_ID, "firm FIRM1");

        assertThat(capture.captures).hasSize(1);
        TradingSessionStatusDecoder decoder =
                decodeFromEncoder((TradingSessionStatusEncoder) capture.captures.get(0).encoder);
        assertThat(decoder.tradSesStatus()).isEqualTo(3);
        assertThat(new String(decoder.text(), 0, decoder.textLength()))
                .startsWith("Kill switch activated");
        assertThat(new String(decoder.tradingSessionID(), 0, decoder.tradingSessionIDLength()))
                .isEqualTo("SESSION");
    }

    @Test
    @DisplayName("notify kill switch released with server session dispatches resumed status")
    void notifyKillSwitchReleasedWithServerSessionDispatchesResumedStatus() {
        CapturingSender capture = new CapturingSender();
        ArtioKillSwitchNotifier notifier = new ArtioKillSwitchNotifier(SESSION_ID, capture);

        notifier.notifyKillSwitchReleased(SESSION_ID, "firm FIRM1");

        assertThat(capture.captures).hasSize(1);
        TradingSessionStatusDecoder decoder =
                decodeFromEncoder((TradingSessionStatusEncoder) capture.captures.get(0).encoder);
        assertThat(decoder.tradSesStatus()).isEqualTo(17);
        assertThat(new String(decoder.text(), 0, decoder.textLength()))
                .startsWith("Kill switch released");
    }

    /// Encodes the supplied encoder and decodes it back to verify the
    /// wire bytes. Mirrors the QFJ side's `Message.getString(...)`
    /// assertions but via the generated Artio decoder.
    private static TradingSessionStatusDecoder decodeFromEncoder(final TradingSessionStatusEncoder enc) {
        ArtioOutboundTestSupport.EncodedFrame frame = ArtioOutboundTestSupport.encode(enc);
        TradingSessionStatusDecoder decoder = new TradingSessionStatusDecoder();
        decoder.decode(frame.ascii(), frame.offset(), frame.length());
        return decoder;
    }

    /// Capturing sender — records each `(encoder, sessionId)` pair
    /// passed in. Production wires `Session::send`.
    private static final class CapturingSender implements ArtioKillSwitchNotifier.ArtioMessageSender {
        private final List<Capture> captures = new ArrayList<>();

        @Override
        public boolean send(final Encoder encoder, final String sessionId) {
            captures.add(new Capture(encoder, sessionId));
            return true;
        }
    }

    private record Capture(Encoder encoder, String sessionId) { }
}
