package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class RfqEnumTest {

    @Test
    void should_haveCorrectWireValues_forRfqSide() {
        assertThat(RfqSide.BUY.wireValue()).isEqualTo(0);
        assertThat(RfqSide.SELL.wireValue()).isEqualTo(1);
        assertThat(RfqSide.TWO_WAY.wireValue()).isEqualTo(2);
    }

    @Test
    void should_haveCorrectWireValues_forRfqCommandType() {
        assertThat(RfqCommandType.QUOTE_REQUEST.wireValue()).isEqualTo(1);
        assertThat(RfqCommandType.QUOTE.wireValue()).isEqualTo(2);
        assertThat(RfqCommandType.QUOTE_CANCEL.wireValue()).isEqualTo(3);
        assertThat(RfqCommandType.QUOTE_RESPONSE.wireValue()).isEqualTo(4);
        assertThat(RfqCommandType.TIMER_EXPIRY.wireValue()).isEqualTo(5);
    }

    @Test
    void should_haveCorrectWireValues_forRfqEventType() {
        assertThat(RfqEventType.QUOTE_REQUEST_BROADCAST.wireValue()).isEqualTo(1);
        assertThat(RfqEventType.QUOTE_STATUS_UPDATE.wireValue()).isEqualTo(2);
        assertThat(RfqEventType.QUOTE_PRESENTED.wireValue()).isEqualTo(3);
        assertThat(RfqEventType.TRADE_EXECUTED.wireValue()).isEqualTo(4);
        assertThat(RfqEventType.RFQ_CANCELLED.wireValue()).isEqualTo(5);
        assertThat(RfqEventType.QUOTE_EXPIRED.wireValue()).isEqualTo(6);
    }

    @Test
    void should_haveAllStates_forRfqSessionState() {
        assertThat(RfqSessionState.values()).containsExactlyInAnyOrder(
                RfqSessionState.OPEN,
                RfqSessionState.QUOTES_PRESENTED,
                RfqSessionState.NEGOTIATING,
                RfqSessionState.EXECUTED,
                RfqSessionState.EXPIRED,
                RfqSessionState.CANCELLED
        );
    }

    @Test
    void should_haveAllStages_forRfqStage() {
        assertThat(RfqStage.values()).containsExactlyInAnyOrder(
                RfqStage.QUOTE_PRESENTATION,
                RfqStage.TRADE_EXECUTION
        );
    }

    @Test
    void should_haveCorrectWireValues_forTimerType() {
        assertThat(TimerType.WINDOW_EXPIRED.wireValue()).isEqualTo(1);
        assertThat(TimerType.QUOTE_EXPIRED.wireValue()).isEqualTo(2);
    }

    @Test
    void should_haveAllModes_forTradingMode() {
        assertThat(TradingMode.values()).containsExactlyInAnyOrder(
                TradingMode.ORDER,
                TradingMode.RFQ,
                TradingMode.BOTH
        );
    }

    @Test
    void should_haveNoDuplicateWireValues_forRfqCommandType() {
        Set<Integer> wireValues = Arrays.stream(RfqCommandType.values())
                .map(RfqCommandType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(RfqCommandType.values().length);
    }

    @Test
    void should_haveNoDuplicateWireValues_forRfqEventType() {
        Set<Integer> wireValues = Arrays.stream(RfqEventType.values())
                .map(RfqEventType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(RfqEventType.values().length);
    }

    @Test
    void should_haveNoDuplicateWireValues_forCommandType() {
        Set<Integer> wireValues = Arrays.stream(CommandType.values())
                .map(CommandType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(CommandType.values().length);
    }

    @Test
    void should_haveNoDuplicateWireValues_forEventType() {
        Set<Integer> wireValues = Arrays.stream(EventType.values())
                .map(EventType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(EventType.values().length);
    }

    @Test
    void should_haveNoDuplicateWireValues_forExecType() {
        Set<Integer> wireValues = Arrays.stream(ExecType.values())
                .map(ExecType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(ExecType.values().length);
    }
}
