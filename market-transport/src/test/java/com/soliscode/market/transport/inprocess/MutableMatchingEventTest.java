package com.soliscode.market.transport.inprocess;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MutableMatchingEventTest {

    @Test
    void should_buildWithFluentSetters_when_allFieldsSet() {
        MutableMatchingEvent evt = new MutableMatchingEvent()
                .eventType(1)
                .orderId(555L)
                .execType(2)
                .fillPrice(10000L)
                .fillQuantity(100L)
                .leavesQuantity(0L)
                .cumulativeQuantity(100L)
                .eventSeqNo(42L)
                .receiptTimestampNs(111L)
                .executionTimestampNs(222L)
                .clOrdId("EVT-001");

        assertThat(evt.eventType()).isEqualTo(1);
        assertThat(evt.orderId()).isEqualTo(555L);
        assertThat(evt.execType()).isEqualTo(2);
        assertThat(evt.fillPrice()).isEqualTo(10000L);
        assertThat(evt.fillQuantity()).isEqualTo(100L);
        assertThat(evt.leavesQuantity()).isEqualTo(0L);
        assertThat(evt.cumulativeQuantity()).isEqualTo(100L);
        assertThat(evt.eventSeqNo()).isEqualTo(42L);
        assertThat(evt.receiptTimestampNs()).isEqualTo(111L);
        assertThat(evt.executionTimestampNs()).isEqualTo(222L);
        assertThat(evt.clOrdId()).isEqualTo("EVT-001");
    }

    @Test
    void should_resetAllFields_when_resetCalled() {
        MutableMatchingEvent evt = new MutableMatchingEvent()
                .eventType(1)
                .orderId(999L)
                .fillPrice(50000L)
                .clOrdId("TEST");
        evt.reset();

        assertThat(evt.eventType()).isEqualTo(0);
        assertThat(evt.orderId()).isEqualTo(0L);
        assertThat(evt.fillPrice()).isEqualTo(0L);
        assertThat(evt.clOrdId()).isEmpty();
    }

    @Test
    void should_defaultClOrdId_to_empty() {
        MutableMatchingEvent evt = new MutableMatchingEvent();
        assertThat(evt.clOrdId()).isEmpty();
    }

    @Test
    void should_returnSameInstance_when_fluent_chaining() {
        MutableMatchingEvent evt = new MutableMatchingEvent();
        MutableMatchingEvent result = evt.eventType(1).orderId(2L).execType(0);
        assertThat(result).isSameAs(evt);
    }

    @Test
    void should_allowMaxLongValues_when_boundary() {
        MutableMatchingEvent evt = new MutableMatchingEvent()
                .orderId(Long.MAX_VALUE)
                .fillPrice(Long.MAX_VALUE)
                .fillQuantity(Long.MAX_VALUE)
                .leavesQuantity(Long.MAX_VALUE);
        assertThat(evt.orderId()).isEqualTo(Long.MAX_VALUE);
        assertThat(evt.fillPrice()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @SuppressWarnings("NullAway")
    void should_handleNullClOrdId_gracefully() {
        MutableMatchingEvent evt = new MutableMatchingEvent().clOrdId(null);
        assertThat(evt.clOrdId()).isEmpty();
    }

    @Test
    void should_implementMatchingEventInterface() {
        MatchingEvent evt = new MutableMatchingEvent()
                .eventType(1).orderId(42L).execType(2);
        assertThat(evt.eventType()).isEqualTo(1);
        assertThat(evt.orderId()).isEqualTo(42L);
        assertThat(evt.execType()).isEqualTo(2);
    }

    @Test
    void should_initialiseAllFieldsToZero_when_constructed() {
        MutableMatchingEvent evt = new MutableMatchingEvent();
        assertThat(evt.eventType()).isEqualTo(0);
        assertThat(evt.orderId()).isEqualTo(0L);
        assertThat(evt.execType()).isEqualTo(0);
        assertThat(evt.fillPrice()).isEqualTo(0L);
        assertThat(evt.fillQuantity()).isEqualTo(0L);
        assertThat(evt.leavesQuantity()).isEqualTo(0L);
        assertThat(evt.cumulativeQuantity()).isEqualTo(0L);
        assertThat(evt.eventSeqNo()).isEqualTo(0L);
        assertThat(evt.receiptTimestampNs()).isEqualTo(0L);
        assertThat(evt.executionTimestampNs()).isEqualTo(0L);
        assertThat(evt.clOrdId()).isEmpty();
    }
}
