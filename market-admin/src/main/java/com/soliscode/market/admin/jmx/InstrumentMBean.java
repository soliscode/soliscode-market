/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.jmx;

import java.util.Comparator;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.springframework.jmx.export.annotation.ManagedAttribute;
import org.springframework.jmx.export.annotation.ManagedOperation;
import org.springframework.jmx.export.annotation.ManagedOperationParameter;
import org.springframework.jmx.export.annotation.ManagedOperationParameters;
import org.springframework.jmx.export.annotation.ManagedResource;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.Principal;

/// JMX MBean facade for `InstrumentService`. Feature 031 Phase 6.
///
/// Exposes read-only queries and operator halt/resume/suspend/unsuspend via JMX
/// for operators using legacy JMX tooling. Create/update operations require
/// rich structured input and are intentionally REST-only.
///
/// Thread safety: all operations delegate to the thread-safe `InstrumentService`.
@ManagedResource(
        objectName = "com.soliscode.market:type=Instruments,name=InstrumentService",
        description = "Instrument service — Feature 031 Phase 6")
public class InstrumentMBean {

    private final InstrumentService instrumentService;

    /// Creates the MBean with the underlying service.
    ///
    /// @param instrumentServiceArg the instrument service to expose
    public InstrumentMBean(final InstrumentService instrumentServiceArg) {
        this.instrumentService = instrumentServiceArg;
    }

    /// Returns the number of registered instruments.
    ///
    /// @return instrument count
    @ManagedAttribute(description = "Number of registered instruments")
    public int getInstrumentCount() {
        return instrumentService.allInstruments().size();
    }

    /// Returns a summary of all instruments (one line per instrument).
    ///
    /// @return formatted instrument list
    @ManagedAttribute(description = "All instruments — id|symbol|halted|suspended per line")
    public String getInstrumentSummary() {
        return instrumentService.allInstruments().stream()
                .sorted(Comparator.comparingInt(Instrument::id))
                .map(i -> i.id() + "|" + i.symbol()
                         + "|halted=" + i.halted()
                         + "|suspended=" + i.suspended())
                .collect(Collectors.joining("\n"));
    }

    /// Looks up an instrument by id.
    ///
    /// @param instrumentId instrument id
    /// @return formatted instrument detail, or "NOT_FOUND"
    @ManagedOperation(description = "Find an instrument by id")
    @ManagedOperationParameters(
            @ManagedOperationParameter(name = "instrumentId", description = "Instrument id"))
    public String findInstrument(final int instrumentId) {
        Optional<Instrument> maybeI = instrumentService.findInstrument(instrumentId);
        return maybeI.map(Object::toString).orElse("NOT_FOUND: instrument " + instrumentId);
    }

    /// Looks up an instrument by FIX symbol.
    ///
    /// @param symbol FIX Symbol (tag 55)
    /// @return formatted instrument detail, or "NOT_FOUND"
    @ManagedOperation(description = "Find an instrument by FIX symbol")
    @ManagedOperationParameters(
            @ManagedOperationParameter(name = "symbol", description = "FIX Symbol (tag 55)"))
    public String findInstrumentBySymbol(final String symbol) {
        Optional<Instrument> maybeI = instrumentService.findInstrumentBySymbol(symbol);
        return maybeI.map(Object::toString).orElse("NOT_FOUND: symbol " + symbol);
    }

    /// Halts trading on an instrument.
    ///
    /// @param instrumentId instrument id
    /// @param reason        mandatory non-blank reason for audit
    /// @return "OK" or error message
    @ManagedOperation(description = "Halt an instrument (same as POST /admin/instruments/{id}/halt)")
    @ManagedOperationParameters({
            @ManagedOperationParameter(name = "instrumentId", description = "Instrument id"),
            @ManagedOperationParameter(name = "reason", description = "Mandatory reason for audit")
    })
    public String haltInstrument(final int instrumentId, final String reason) {
        return awaitVoid(instrumentService.haltInstrument(instrumentId, jmxPrincipal(), reason));
    }

    /// Resumes a halted instrument.
    ///
    /// @param instrumentId instrument id
    /// @param reason        mandatory non-blank reason for audit
    /// @return "OK" or error message
    @ManagedOperation(description = "Resume a halted instrument (same as POST /admin/instruments/{id}/resume)")
    @ManagedOperationParameters({
            @ManagedOperationParameter(name = "instrumentId", description = "Instrument id"),
            @ManagedOperationParameter(name = "reason", description = "Mandatory reason for audit")
    })
    public String resumeInstrument(final int instrumentId, final String reason) {
        return awaitVoid(instrumentService.resumeInstrument(instrumentId, jmxPrincipal(), reason));
    }

    /// Suspends an instrument.
    ///
    /// @param instrumentId instrument id
    /// @param reason        mandatory non-blank reason for audit
    /// @return "OK" or error message
    @ManagedOperation(description = "Suspend an instrument (same as POST /admin/instruments/{id}/suspend)")
    @ManagedOperationParameters({
            @ManagedOperationParameter(name = "instrumentId", description = "Instrument id"),
            @ManagedOperationParameter(name = "reason", description = "Mandatory reason for audit")
    })
    public String suspendInstrument(final int instrumentId, final String reason) {
        return awaitVoid(instrumentService.suspendInstrument(instrumentId, jmxPrincipal(), reason));
    }

    /// Unsuspends an instrument.
    ///
    /// @param instrumentId instrument id
    /// @param reason        mandatory non-blank reason for audit
    /// @return "OK" or error message
    @ManagedOperation(description = "Unsuspend an instrument (same as POST /admin/instruments/{id}/unsuspend)")
    @ManagedOperationParameters({
            @ManagedOperationParameter(name = "instrumentId", description = "Instrument id"),
            @ManagedOperationParameter(name = "reason", description = "Mandatory reason for audit")
    })
    public String unsuspendInstrument(final int instrumentId, final String reason) {
        return awaitVoid(instrumentService.unsuspendInstrument(instrumentId, jmxPrincipal(), reason));
    }

    private static String awaitVoid(final CompletableFuture<Void> future) {
        try {
            future.get(5, TimeUnit.SECONDS);
            return "OK";
        } catch (final ExecutionException ex) {
            return "ERROR: " + ex.getCause();
        } catch (final TimeoutException ex) {
            return "ERROR: timed out";
        } catch (final InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "ERROR: interrupted";
        }
    }

    private static Principal jmxPrincipal() {
        return new Principal("jmx", Set.of("VENUE_OPERATOR"), "jmx:local");
    }
}
