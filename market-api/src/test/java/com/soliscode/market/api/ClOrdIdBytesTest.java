/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0606 (ADR 064): a `ClOrdID` given as bytes without a `String`, a fill's firm and flags by default, and a venue
/// clock's time at a real instant.
@Tag("unit")
class ClOrdIdBytesTest {

    @Test
    @DisplayName("a text's characters are written as bytes, up to the slot and to a NUL; null writes none")
    void asciiInto() {
        byte[] slot = new byte[4];
        assertThat(MatchingEvent.asciiInto("AB", slot)).isEqualTo(2);
        assertThat(new String(slot, 0, 2, StandardCharsets.US_ASCII)).isEqualTo("AB");
        assertThat(MatchingEvent.asciiInto("ABCDEF", slot)).as("cut at the slot").isEqualTo(4);
        assertThat(MatchingEvent.asciiInto("A\0B", slot)).as("stops at a NUL").isEqualTo(1);
        assertThat(MatchingEvent.asciiInto(null, slot)).isZero();
    }

    @Test
    @DisplayName("an event and a command give their ClOrdID as bytes by default; an event has no firm or flags")
    void theDefaults() {
        MatchingEvent event = event("EV-1");
        byte[] slot = new byte[MatchingEvent.CL_ORD_ID_BYTES];
        assertThat(event.clOrdIdBytes(slot)).isEqualTo(4);
        assertThat(event.firmId()).isZero();
        assertThat(event.execInstFlags()).isZero();
        MatchingCommand command = (MatchingCommand) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {MatchingCommand.class}, (proxy, method, args) -> {
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    return method.getName().equals("clOrdId") ? "CMD-22" : null;
                });
        assertThat(command.clOrdIdBytes(slot)).isEqualTo(6);
        assertThat(new String(slot, 0, 6, StandardCharsets.US_ASCII)).isEqualTo("CMD-22");
    }

    @Test
    @DisplayName("a venue clock's time at a real instant: real time on the system clock, scaled on a scaled one")
    void venueMillisAt() {
        long real = RealTime.millis() - 10_000L;
        assertThat(VenueClock.SYSTEM.venueMillisAt(real)).isBetween(real - 1_000L, real + 1_000L);
        Instant now = Instant.ofEpochMilli(RealTime.millis());
        ScaledVenueClock offset = new ScaledVenueClock(now.minus(Duration.ofHours(6)), now, 1.0d);
        assertThat(offset.venueMillisAt(real)).isBetween(real - Duration.ofHours(6).toMillis() - 1_000L,
                real - Duration.ofHours(6).toMillis() + 1_000L);
        ScaledVenueClock fast = new ScaledVenueClock(now, now, 2.0d);
        assertThat(fast.venueMillisAt(real)).as("10 real seconds ago is 20 venue seconds ago")
                .isBetween(now.toEpochMilli() - 21_000L, now.toEpochMilli() - 19_000L);
    }

    private static MatchingEvent event(final String clOrdId) {
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return 1L; }
            @Override public int execType() { return 2; }
            @Override public long fillPrice() { return 0L; }
            @Override public long fillQuantity() { return 0L; }
            @Override public long leavesQuantity() { return 0L; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return 0L; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return clOrdId; }
        };
    }
}
