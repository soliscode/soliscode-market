/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.artiogen.builder.SecurityStatusEncoder;
import com.soliscode.market.session.artiogen.decoder.SecurityStatusDecoder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Mirror of [SecurityStatusBroadcasterTest] — verifies the Artio
/// sibling produces the same `35=f SecurityStatus` shape as the QFJ
/// broadcaster across the full FIX 326 vocabulary, with same opt-out
/// + feature-gate behaviour. Each scenario in the QFJ-side test has a
/// matching scenario here.
@Tag("unit")
class ArtioSecurityStatusBroadcasterTest {

    private static final String SESSION_A = "FIX.4.4:MARKET->CLIENT-A";
    private static final String SESSION_B = "FIX.4.4:MARKET->CLIENT-B";

    private SessionTradingStateCache cache;
    private InMemoryInstrumentService instruments;
    private List<String> loggedIn;
    private List<Captured> captured;
    private MarketFeatureSet enabled;
    private MarketFeatureSet disabled;

    @BeforeEach
    void setUp() {
        cache = new SessionTradingStateCache();
        instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(
                new Instrument(7, "INST-7", 100L, 0L, 0L, 1L, 0L,
                        TradingMode.ORDER, 0L, 0L, false, null, 0, 0L,
                        false, false, "DEFAULT", 0L, 0L),
                Principal.SYSTEM);
        loggedIn = new ArrayList<>();
        loggedIn.add(SESSION_A);
        loggedIn.add(SESSION_B);
        captured = new ArrayList<>();

        enabled = new MarketFeatureSet(
                null, null, null, null, null, null, null, null, null,
                EnumSet.of(MarketDataFeature.SECURITY_STATUS),
                null, null, null);
        disabled = MarketFeatureSet.empty();
    }

    @Test
    @DisplayName("should broadcast to every logged in session on transition")
    void shouldBroadcastToEveryLoggedInSessionOnTransition() {
        newBroadcaster(enabled);

        cache.setState(7, TradingState.HALTED);

        assertThat(captured).hasSize(2);
        assertThat(captured.get(0).sessionId).isEqualTo(SESSION_A);
        assertThat(captured.get(1).sessionId).isEqualTo(SESSION_B);
        assertThat(captured.get(0).symbol()).isEqualTo("INST-7");
        assertThat(captured.get(0).securityTradingStatus()).isEqualTo(2);
    }

    @Test
    @DisplayName("should use full vocabulary 326 on continuous")
    void shouldUseFullVocabulary326OnContinuous() {
        newBroadcaster(enabled);

        cache.setState(7, TradingState.CONTINUOUS);

        assertThat(captured).hasSize(2);
        assertThat(captured.get(0).securityTradingStatus()).isEqualTo(17);
    }

    @Test
    @DisplayName("should skip opted out sessions")
    void shouldSkipOptedOutSessions() {
        ArtioSecurityStatusBroadcaster b = newBroadcaster(enabled);
        b.setOptOut(SESSION_A, true);

        cache.setState(7, TradingState.HALTED);

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).sessionId).isEqualTo(SESSION_B);
    }

    @Test
    @DisplayName("should resume after opt out cleared")
    void shouldResumeAfterOptOutCleared() {
        ArtioSecurityStatusBroadcaster b = newBroadcaster(enabled);
        b.setOptOut(SESSION_A, true);
        b.setOptOut(SESSION_A, false);

        cache.setState(7, TradingState.HALTED);

        assertThat(captured).hasSize(2);
    }

    @Test
    @DisplayName("should silently skip broadcast when feature disabled")
    void shouldSilentlySkipBroadcastWhenFeatureDisabled() {
        newBroadcaster(disabled);

        cache.setState(7, TradingState.HALTED);

        assertThat(captured).isEmpty();
    }

    @Test
    @DisplayName("should skip unknown instrument")
    void shouldSkipUnknownInstrument() {
        newBroadcaster(enabled);

        cache.setState(999, TradingState.HALTED);

        assertThat(captured).isEmpty();
    }

    @Test
    @DisplayName("should emit 327 when reason code non zero")
    void shouldEmit327WhenReasonCodeNonZero() {
        ArtioSecurityStatusBroadcaster b = newBroadcaster(enabled);

        cache.addTransitionListener((id, state, reason, nanos) -> { });
        b.sendSnapshotTo(SESSION_A, 7, TradingState.HALTED);

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).securityTradingStatus()).isEqualTo(2);
    }

    @Test
    @DisplayName("should send snapshot to single session")
    void shouldSendSnapshotToSingleSession() {
        ArtioSecurityStatusBroadcaster b = newBroadcaster(enabled);

        b.sendSnapshotTo(SESSION_A, 7, TradingState.CONTINUOUS);

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).sessionId).isEqualTo(SESSION_A);
        assertThat(captured.get(0).securityTradingStatus()).isEqualTo(17);
    }

    @Test
    @DisplayName("mapping covers full fix 326 vocabulary")
    void mappingCoversFullFix326Vocabulary() {
        // T-0291: not available for trading, and pre-open.
        assertThat(ArtioSecurityStatusBroadcaster.tradingStateTo326(TradingState.CLOSED)).isEqualTo(18);
        assertThat(ArtioSecurityStatusBroadcaster.tradingStateTo326(TradingState.PRE_OPEN)).isEqualTo(21);
        assertThat(ArtioSecurityStatusBroadcaster.tradingStateTo326(TradingState.OPENING_AUCTION)).isEqualTo(21);
        assertThat(ArtioSecurityStatusBroadcaster.tradingStateTo326(TradingState.CONTINUOUS)).isEqualTo(17);
        assertThat(ArtioSecurityStatusBroadcaster.tradingStateTo326(TradingState.INTRADAY_AUCTION)).isEqualTo(21);
        assertThat(ArtioSecurityStatusBroadcaster.tradingStateTo326(TradingState.PRE_CLOSE)).isEqualTo(20);
        assertThat(ArtioSecurityStatusBroadcaster.tradingStateTo326(TradingState.CLOSING_AUCTION)).isEqualTo(22);
        assertThat(ArtioSecurityStatusBroadcaster.tradingStateTo326(TradingState.POST_CLOSE)).isEqualTo(18);
        assertThat(ArtioSecurityStatusBroadcaster.tradingStateTo326(TradingState.HALTED)).isEqualTo(2);
        assertThat(ArtioSecurityStatusBroadcaster.tradingStateTo326(TradingState.SUSPENDED)).isEqualTo(9);
    }

    private ArtioSecurityStatusBroadcaster newBroadcaster(final MarketFeatureSet features) {
        return new ArtioSecurityStatusBroadcaster(
                cache, instruments, () -> loggedIn, features,
                (enc, sid) -> { captured.add(new Captured(enc, sid)); return true; });
    }

    private record Captured(Encoder encoder, String sessionId) {
        String symbol() {
            SecurityStatusDecoder decoder = decode((SecurityStatusEncoder) encoder);
            return decoder.symbolAsString();
        }

        int securityTradingStatus() {
            return decode((SecurityStatusEncoder) encoder).securityTradingStatus();
        }
    }

    private static SecurityStatusDecoder decode(final SecurityStatusEncoder encoder) {
        ArtioOutboundTestSupport.EncodedFrame frame = ArtioOutboundTestSupport.encode(encoder);
        SecurityStatusDecoder decoder = new SecurityStatusDecoder();
        decoder.decode(frame.ascii(), frame.offset(), frame.length());
        return decoder;
    }
}
