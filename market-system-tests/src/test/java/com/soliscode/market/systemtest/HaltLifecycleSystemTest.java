package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.MsgType;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0035 — end-to-end lifecycle for per-instrument halt signalling:
/// subscribe → halt instrument → assert `35=f` broadcast received →
/// submit order → assert `35=8` rejection → resume → assert `35=f`
/// broadcast received → submit order → fills cleanly. Drives the full
/// stack via the FIX wire, using `SessionTradingStateCache.setState` as
/// the halt trigger (mirrors the `TradingScheduler` / admin command
/// write path).
///
/// Sister test to [TradingStateSystemTest], which covers the
/// PreTradeValidator reject vocabulary; this test focuses on the
/// `35=f` broadcast contract added in T-0035.
class HaltLifecycleSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int INSTRUMENT_AAPL = 1;

    @Autowired
    private SessionTradingStateCache sessionTradingStateCache;

    @BeforeEach
    void ensureContinuous() {
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CONTINUOUS);
        orderEntryClient.clearCaptured();
    }

    @AfterEach
    void restoreContinuous() {
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CONTINUOUS);
    }

    @Test
    void haltLifecycle_broadcastsSecurityStatus_rejectsOrders_thenResumes() {
        // 1. Halt AAPL — broadcaster fires 35=f with 326=2 (TradingHalt).
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.HALTED);

        Message haltStatus = awaitSecurityStatus("AAPL", 2, TIMEOUT);
        assertThat(stringField(haltStatus, 55))
                .as("35=f Symbol (55) for halt broadcast")
                .isEqualTo("AAPL");

        // 2. New order during halt is rejected (ExecType=8).
        String haltedOrder = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(haltedOrder).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("89").build());
        Message rejected = orderEntryClient.awaitExecReport(haltedOrder, TIMEOUT);
        assertThat(charField(rejected, 150))
                .as("ExecType (150) during halt")
                .isEqualTo('8');

        // 3. Resume to CONTINUOUS — broadcaster fires 35=f with 326=17 (ReadyToTrade).
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.CONTINUOUS);
        awaitSecurityStatus("AAPL", 17, TIMEOUT);

        // 4. New order after resume is accepted (ExecType=0).
        orderEntryClient.clearCaptured();
        String resumedOrder = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(resumedOrder).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("88").build());
        Message ack = orderEntryClient.awaitExecReport(resumedOrder, TIMEOUT);
        assertThat(charField(ack, 150))
                .as("ExecType (150) after resume")
                .isEqualTo('0');
    }

    @Test
    void haltLifecycle_emitsFullFix326Vocabulary() {
        // Lock in two of the multi-digit 326 codes T-0035's SPI widening unlocked.
        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.PRE_OPEN);
        awaitSecurityStatus("AAPL", 20, TIMEOUT);

        sessionTradingStateCache.setState(INSTRUMENT_AAPL, TradingState.OPENING_AUCTION);
        awaitSecurityStatus("AAPL", 21, TIMEOUT);
    }

    // ----- helpers -----

    /// Waits for a `35=f` carrying the given Symbol + SecurityTradingStatus.
    /// Tolerant of stray broadcasts from setUp/AfterEach or scheduler ticks.
    private Message awaitSecurityStatus(final String symbol, final int status,
                                         final Duration timeout) {
        final long deadline = System.nanoTime() + timeout.toNanos();
        int lastChecked = 0;
        while (System.nanoTime() < deadline) {
            List<Message> snapshot = orderEntryClient.capturedMessages();
            for (int i = lastChecked; i < snapshot.size(); i++) {
                Message m = snapshot.get(i);
                if (!"f".equals(safeMsgType(m))) {
                    continue;
                }
                if (symbol.equals(stringField(m, 55))
                        && intField(m, 326) == status) {
                    return m;
                }
            }
            lastChecked = snapshot.size();
            LockSupport.parkNanos(50_000_000L);
        }
        throw new AssertionError("No 35=f with symbol=" + symbol
                + " 326=" + status + " within " + timeout);
    }

    private static String safeMsgType(final Message msg) {
        try {
            return msg.getHeader().getString(MsgType.FIELD);
        } catch (quickfix.FieldNotFound e) {
            return "";
        }
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char charField(final Message msg, final int tag) {
        try {
            return msg.getChar(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found in " + msg, e);
        }
    }

    private static int intField(final Message msg, final int tag) {
        try {
            return msg.getInt(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found in " + msg, e);
        }
    }

    private static String stringField(final Message msg, final int tag) {
        try {
            return msg.getString(tag);
        } catch (quickfix.FieldNotFound e) {
            return "";
        }
    }
}
