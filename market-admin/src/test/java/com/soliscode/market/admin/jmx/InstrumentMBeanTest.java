/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.jmx;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;

/// Unit tests for [InstrumentMBean]. Modeled on `MembershipMBeanTest` /
/// `SystemConfigMBeanTest`. Feature 031 Phase 6 / T-0164.
@Tag("unit")
class InstrumentMBeanTest {

    @SuppressWarnings("NullAway")
    private InstrumentService service;
    @SuppressWarnings("NullAway")
    private InstrumentMBean mbean;

    @BeforeEach
    void setUp() {
        service = Mockito.mock(InstrumentService.class);
        mbean = new InstrumentMBean(service);
    }

    private static Instrument instrument(final int id, final String symbol,
                                         final boolean halted, final boolean suspended) {
        return new Instrument(id, symbol, 100L, 0L, 0L, 1L, 0L, TradingMode.BOTH,
                0L, 0L, false, null, 0, 0L, halted, suspended, "DEFAULT", 0L, 0L);
    }

    // ------------------------------------------------------------------
    // getInstrumentCount
    // ------------------------------------------------------------------

    @Test
    @DisplayName("get instrument count returns size")
    void getInstrumentCountReturnsSize() {
        Mockito.when(service.allInstruments()).thenReturn(List.of(
                instrument(1, "AAA", false, false),
                instrument(2, "BBB", false, false)));

        assertThat(mbean.getInstrumentCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("get instrument count empty returns zero")
    void getInstrumentCountEmptyReturnsZero() {
        Mockito.when(service.allInstruments()).thenReturn(List.of());

        assertThat(mbean.getInstrumentCount()).isEqualTo(0);
    }

    // ------------------------------------------------------------------
    // getInstrumentSummary
    // ------------------------------------------------------------------

    @Test
    @DisplayName("get instrument summary formats and sorts by id")
    void getInstrumentSummaryFormatsAndSortsById() {
        // Supplied out of order: 3, 1, 2 — must come back sorted 1, 2, 3.
        Mockito.when(service.allInstruments()).thenReturn(List.of(
                instrument(3, "CCC", false, true),
                instrument(1, "AAA", true, false),
                instrument(2, "BBB", false, false)));

        String summary = mbean.getInstrumentSummary();

        assertThat(summary).isEqualTo(
                "1|AAA|halted=true|suspended=false\n"
                        + "2|BBB|halted=false|suspended=false\n"
                        + "3|CCC|halted=false|suspended=true");
        assertThat(summary.indexOf("1|AAA")).isLessThan(summary.indexOf("2|BBB"));
        assertThat(summary.indexOf("2|BBB")).isLessThan(summary.indexOf("3|CCC"));
    }

    @Test
    @DisplayName("get instrument summary empty returns empty string")
    void getInstrumentSummaryEmptyReturnsEmptyString() {
        Mockito.when(service.allInstruments()).thenReturn(List.of());

        assertThat(mbean.getInstrumentSummary()).isEmpty();
    }

    // ------------------------------------------------------------------
    // findInstrument
    // ------------------------------------------------------------------

    @Test
    @DisplayName("find instrument hit returns to string")
    void findInstrumentHitReturnsToString() {
        Instrument inst = instrument(7, "ZZZ", false, false);
        Mockito.when(service.findInstrument(7)).thenReturn(Optional.of(inst));

        assertThat(mbean.findInstrument(7)).isEqualTo(inst.toString());
    }

    @Test
    @DisplayName("find instrument miss returns not found")
    void findInstrumentMissReturnsNotFound() {
        Mockito.when(service.findInstrument(99)).thenReturn(Optional.empty());

        assertThat(mbean.findInstrument(99)).isEqualTo("NOT_FOUND: instrument 99");
    }

    // ------------------------------------------------------------------
    // findInstrumentBySymbol
    // ------------------------------------------------------------------

    @Test
    @DisplayName("find instrument by symbol hit returns to string")
    void findInstrumentBySymbolHitReturnsToString() {
        Instrument inst = instrument(5, "MSFT", false, false);
        Mockito.when(service.findInstrumentBySymbol("MSFT")).thenReturn(Optional.of(inst));

        assertThat(mbean.findInstrumentBySymbol("MSFT")).isEqualTo(inst.toString());
    }

    @Test
    @DisplayName("find instrument by symbol miss returns not found")
    void findInstrumentBySymbolMissReturnsNotFound() {
        Mockito.when(service.findInstrumentBySymbol("XXX")).thenReturn(Optional.empty());

        assertThat(mbean.findInstrumentBySymbol("XXX")).isEqualTo("NOT_FOUND: symbol XXX");
    }

    // ------------------------------------------------------------------
    // halt / resume / suspend / unsuspend — success returns "OK"
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt instrument success returns ok")
    void haltInstrumentSuccessReturnsOk() {
        Mockito.when(service.haltInstrument(anyInt(), Mockito.any(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        assertThat(mbean.haltInstrument(1, "circuit breaker")).isEqualTo("OK");
    }

    @Test
    @DisplayName("resume instrument success returns ok")
    void resumeInstrumentSuccessReturnsOk() {
        Mockito.when(service.resumeInstrument(anyInt(), Mockito.any(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        assertThat(mbean.resumeInstrument(1, "cleared")).isEqualTo("OK");
    }

    @Test
    @DisplayName("suspend instrument success returns ok")
    void suspendInstrumentSuccessReturnsOk() {
        Mockito.when(service.suspendInstrument(anyInt(), Mockito.any(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        assertThat(mbean.suspendInstrument(2, "regulatory")).isEqualTo("OK");
    }

    @Test
    @DisplayName("unsuspend instrument success returns ok")
    void unsuspendInstrumentSuccessReturnsOk() {
        Mockito.when(service.unsuspendInstrument(anyInt(), Mockito.any(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        assertThat(mbean.unsuspendInstrument(2, "cleared")).isEqualTo("OK");
    }

    // ------------------------------------------------------------------
    // awaitVoid error branches
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt instrument service exception returns error")
    void haltInstrumentServiceExceptionReturnsError() {
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("already halted"));
        Mockito.when(service.haltInstrument(anyInt(), Mockito.any(), anyString()))
                .thenReturn(failed);

        String result = mbean.haltInstrument(1, "reason");

        assertThat(result).startsWith("ERROR: ").contains("already halted");
    }

    @Test
    @DisplayName("suspend instrument timeout returns timed out")
    void suspendInstrumentTimeoutReturnsTimedOut() {
        // A future that never completes forces the 5s get() to time out.
        Mockito.when(service.suspendInstrument(anyInt(), Mockito.any(), anyString()))
                .thenReturn(new CompletableFuture<>());

        String result = mbean.suspendInstrument(1, "reason");

        assertThat(result).isEqualTo("ERROR: timed out");
    }

    // ------------------------------------------------------------------
    // jmxPrincipal — passes role VENUE_OPERATOR
    // ------------------------------------------------------------------

    @Test
    @DisplayName("halt instrument passes jmx principal with venue operator role")
    void haltInstrumentPassesJmxPrincipalWithVenueOperatorRole() {
        Mockito.when(service.haltInstrument(anyInt(), Mockito.any(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));
        ArgumentCaptor<Principal> captor = ArgumentCaptor.forClass(Principal.class);

        mbean.haltInstrument(42, "halt-reason");

        Mockito.verify(service).haltInstrument(Mockito.eq(42), captor.capture(),
                Mockito.eq("halt-reason"));
        Principal who = captor.getValue();
        assertThat(who.name()).isEqualTo("jmx");
        assertThat(who.roles()).contains("VENUE_OPERATOR");
    }
}
