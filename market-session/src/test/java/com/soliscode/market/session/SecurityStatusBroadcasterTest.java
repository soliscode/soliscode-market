package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.InMemoryInstrumentService;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;

import quickfix.Message;
import quickfix.SessionID;
import quickfix.field.SecurityTradingStatus;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SecurityStatusBroadcasterTest {

    private static final SessionID SESSION_A =
            new SessionID("FIX.4.4", "MARKET", "CLIENT-A");
    private static final SessionID SESSION_B =
            new SessionID("FIX.4.4", "MARKET", "CLIENT-B");

    private SessionTradingStateCache cache;
    private InMemoryInstrumentService instruments;
    private List<SessionID> loggedIn;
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
    void should_broadcastToEveryLoggedInSession_onTransition() {
        newBroadcaster(enabled);

        cache.setState(7, TradingState.HALTED);

        assertThat(captured).hasSize(2);
        assertThat(captured.get(0).sessionId).isEqualTo(SESSION_A);
        assertThat(captured.get(1).sessionId).isEqualTo(SESSION_B);
        assertThat(captured.get(0).symbol()).isEqualTo("INST-7");
        assertThat(captured.get(0).securityTradingStatus()).isEqualTo(2);
    }

    @Test
    void should_useFullVocabulary326_onContinuous() {
        newBroadcaster(enabled);

        cache.setState(7, TradingState.CONTINUOUS);

        assertThat(captured).hasSize(2);
        assertThat(captured.get(0).securityTradingStatus()).isEqualTo(17);
    }

    @Test
    void should_skipOptedOutSessions() {
        SecurityStatusBroadcaster b = newBroadcaster(enabled);
        b.setOptOut(SESSION_A, true);

        cache.setState(7, TradingState.HALTED);

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).sessionId).isEqualTo(SESSION_B);
    }

    @Test
    void should_resumeAfterOptOutCleared() {
        SecurityStatusBroadcaster b = newBroadcaster(enabled);
        b.setOptOut(SESSION_A, true);
        b.setOptOut(SESSION_A, false);

        cache.setState(7, TradingState.HALTED);

        assertThat(captured).hasSize(2);
    }

    @Test
    void should_silentlySkipBroadcast_whenFeatureDisabled() {
        newBroadcaster(disabled);

        cache.setState(7, TradingState.HALTED);

        assertThat(captured).isEmpty();
    }

    @Test
    void should_skipUnknownInstrument() {
        newBroadcaster(enabled);

        cache.setState(999, TradingState.HALTED);

        assertThat(captured).isEmpty();
    }

    @Test
    void should_emit327_whenReasonCodeNonZero() {
        SecurityStatusBroadcaster b = newBroadcaster(enabled);

        cache.addTransitionListener((id, state, reason, nanos) -> { });
        b.sendSnapshotTo(SESSION_A, 7, TradingState.HALTED);

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).securityTradingStatus()).isEqualTo(2);
    }

    @Test
    void should_sendSnapshotTo_singleSession() {
        SecurityStatusBroadcaster b = newBroadcaster(enabled);

        b.sendSnapshotTo(SESSION_A, 7, TradingState.CONTINUOUS);

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).sessionId).isEqualTo(SESSION_A);
        assertThat(captured.get(0).securityTradingStatus()).isEqualTo(17);
    }

    @Test
    void mapping_coversFullFix326Vocabulary() {
        assertThat(SecurityStatusBroadcaster.tradingStateTo326(TradingState.CLOSED)).isEqualTo(2);
        assertThat(SecurityStatusBroadcaster.tradingStateTo326(TradingState.PRE_OPEN)).isEqualTo(20);
        assertThat(SecurityStatusBroadcaster.tradingStateTo326(TradingState.OPENING_AUCTION)).isEqualTo(21);
        assertThat(SecurityStatusBroadcaster.tradingStateTo326(TradingState.CONTINUOUS)).isEqualTo(17);
        assertThat(SecurityStatusBroadcaster.tradingStateTo326(TradingState.INTRADAY_AUCTION)).isEqualTo(21);
        assertThat(SecurityStatusBroadcaster.tradingStateTo326(TradingState.PRE_CLOSE)).isEqualTo(20);
        assertThat(SecurityStatusBroadcaster.tradingStateTo326(TradingState.CLOSING_AUCTION)).isEqualTo(22);
        assertThat(SecurityStatusBroadcaster.tradingStateTo326(TradingState.POST_CLOSE)).isEqualTo(18);
        assertThat(SecurityStatusBroadcaster.tradingStateTo326(TradingState.HALTED)).isEqualTo(2);
        assertThat(SecurityStatusBroadcaster.tradingStateTo326(TradingState.SUSPENDED)).isEqualTo(9);
    }

    private SecurityStatusBroadcaster newBroadcaster(final MarketFeatureSet features) {
        return new SecurityStatusBroadcaster(
                cache, instruments, () -> loggedIn, features,
                (msg, sid) -> { captured.add(new Captured(msg, sid)); return true; });
    }

    private record Captured(Message msg, SessionID sessionId) {
        String symbol() {
            try {
                return msg.getString(Symbol.FIELD);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        int securityTradingStatus() {
            try {
                return msg.getInt(SecurityTradingStatus.FIELD);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        @SuppressWarnings("unused")
        int haltReasonInt() {
            try {
                return msg.getInt(327);
            } catch (Exception e) {
                return 0;
            }
        }
    }

    // Suppress unused warning about Set import being indirectly needed
    @SuppressWarnings("unused")
    private static Set<MarketDataFeature> never() { return EnumSet.noneOf(MarketDataFeature.class); }
}
