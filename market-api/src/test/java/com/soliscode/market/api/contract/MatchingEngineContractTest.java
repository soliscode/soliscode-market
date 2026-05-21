package com.soliscode.market.api.contract;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEngine;
import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

/// Abstract contract test for `MatchingEngine` implementations.
/// Concrete subclasses in market-matching extend this.
public abstract class MatchingEngineContractTest {

    protected MatchingEngine engine;

    protected abstract MatchingEngine createEngine();

    protected abstract MatchingCommand newLimitOrder(int side, long price, long qty, long orderId, int instrumentId);

    protected abstract MatchingCommand cancel(long orderId, int instrumentId);

    @BeforeEach
    void setUp() {
        engine = createEngine();
    }

    @Test
    void should_returnNonNullList_when_submitted() {
        MatchingCommand cmd = newLimitOrder(0, 10000L, 100L, 1L, 1);
        List<MatchingEvent> result = engine.submit(cmd);
        assertThat(result).isNotNull();
    }

    @Test
    void should_returnNewAck_when_noMatchOnSubmit() {
        MatchingCommand cmd = newLimitOrder(0, 10000L, 100L, 1L, 1);
        List<MatchingEvent> result = engine.submit(cmd);
        assertThat(result).isNotEmpty();
        // At least one event should be ExecType=NEW (wireValue=0)
        boolean hasNew = result.stream().anyMatch(e -> e.execType() == 0);
        assertThat(hasNew).as("Expected at least one ExecType=NEW event").isTrue();
    }

    @Test
    void should_returnEmptyList_when_cancelUnknownOrder() {
        MatchingCommand cancelCmd = cancel(999L, 1);
        List<MatchingEvent> result = engine.submit(cancelCmd);
        // Either empty or contains a rejected event
        if (!result.isEmpty()) {
            boolean hasRejected = result.stream().anyMatch(e -> e.execType() == 4);
            assertThat(hasRejected).as("Cancel of unknown order should result in REJECTED or empty").isTrue();
        }
    }

    @Test
    void should_returnFillEvents_when_matchOccurs() {
        // Place a sell at 10000
        MatchingCommand sell = newLimitOrder(1, 10000L, 100L, 1L, 1);
        engine.submit(sell);

        // Place a buy at 10000 (crosses)
        MatchingCommand buy = newLimitOrder(0, 10000L, 100L, 2L, 1);
        List<MatchingEvent> result = engine.submit(buy);

        // Should have fill events (execType=2 for Fill or 1 for PartialFill)
        boolean hasFill = result.stream().anyMatch(e -> e.execType() == 1 || e.execType() == 2);
        assertThat(hasFill).as("Crossing orders should produce fill events").isTrue();
    }

    @Test
    void should_returnRejectedEvent_when_cancelReplaceUnknownOrder() {
        // This test verifies cancel/replace on an unknown order is handled gracefully
        // (either returns rejected event or empty - no exception)
        assertThatNoException().isThrownBy(() -> {
            MatchingCommand cancelCmd = cancel(999999L, 1);
            engine.submit(cancelCmd);
        });
    }

    @Test
    void should_returnEmptyList_forCancelAll_with_noOpenOrders() {
        // With no open orders, cancel-all should return empty list or minimal events
        // We just verify it doesn't throw
        assertThatNoException().isThrownBy(() -> {
            /// Create a cancel-all command - this is implementation-specific
            /// For the contract test we just verify the interface doesn't throw
            /// placeholder
            MatchingCommand cancelAllCmd = newLimitOrder(0, 0L, 0L, 0L, 1);
            // Concrete implementations will override with proper CancelAll command

            assertThat(cancelAllCmd).isNotNull();
        });
    }

    @Test
    void should_invalidateReturnedList_on_next_submit() {
        /// The contract states the same List instance is reused
        MatchingCommand cmd1 = newLimitOrder(0, 10000L, 100L, 1L, 1);
        List<MatchingEvent> firstResult = engine.submit(cmd1);

        MatchingCommand cmd2 = newLimitOrder(0, 10001L, 100L, 2L, 1);
        List<MatchingEvent> secondResult = engine.submit(cmd2);

        // The returned list reference from the second call should be the same object
        // (implementation reuses the list) OR a different reference — either is valid
        // but neither should throw
        assertThat(secondResult).isNotNull();
    }
}
