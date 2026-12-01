/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixp.RingFixpMessageStore.Geometry;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 design §3.4 (RTX-4): a message evicted before any connection wrote it is logged at
/// WARN with the configured session, its number and, for an ExecutionReport, its ExecID (T-0433).
/// The test binding (slf4j-simple) writes to the standard error stream, which the test captures.
@Tag("unit")
class FixpEvictionListenerTest {

    private final UnsafeBuffer report = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);
    private final int reportLength = executionReport();

    private int executionReport() {
        MutableOeExecReportView view = new MutableOeExecReportView();
        view.orderId(7L);
        view.execId("EX-42");
        view.execType(OeExecType.NEW);
        view.ordStatus(OeOrdStatus.NEW);
        view.side(OeSide.BUY, 1);
        return new SbeReportEncoder().executionReport(view, false, report, 0);
    }

    /// Appends the messages to a store of one message, so that each evicts the one before, and
    /// returns what was logged.
    private static String evict(final UnsafeBuffer first, final int firstLength, final boolean firstWritten) {
        PrintStream standardError = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        UnsafeBuffer next = new UnsafeBuffer(new byte[16]);
        try (FixpMessageStore store = InMemoryFixpMessageStore.create("CLIENT9", FixpEvictionListener.warning(),
                new Geometry(1, RingFixpMessageStore.MIN_DATA_CAPACITY, 1), 0, 0)) {
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            store.append(first, 0, firstLength, 0, 1);
            if (firstWritten) {
                store.markWritten(1);
            }
            store.append(next, 0, next.capacity(), 0, 2);
        } finally {
            System.setErr(standardError);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("an ExecutionReport evicted unwritten is logged at WARN with the session, the number and its ExecID")
    void namesTheExecId() {
        assertThat(evict(report, reportLength, false)).contains("WARN").contains(
                "FIXP CLIENT9: message 1 (ExecutionReport ExecID=EX-42) evicted from retention before any connection"
                        + " wrote it");
    }

    @Test
    @DisplayName("a message written before its eviction is not logged")
    void writtenIsNotLogged() {
        assertThat(evict(report, reportLength, true)).doesNotContain("evicted");
    }

    @Test
    @DisplayName("another message is named by its template; one too short for a header by its number alone")
    void otherMessages() {
        UnsafeBuffer reject = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);
        int length = new SbeReportEncoder().businessReject(3L, 1, 3, "", "no", reject, 0);
        assertThat(evict(reject, length, false)).contains(
                "FIXP CLIENT9: message 1 (application template 13) evicted from retention");

        UnsafeBuffer notApplied = new UnsafeBuffer(new byte[16]);
        assertThat(evict(notApplied, 16, false)).contains("FIXP CLIENT9: message 1 (session template 0) evicted");

        UnsafeBuffer tiny = new UnsafeBuffer(new byte[8]);
        assertThat(evict(tiny, 8, false)).contains(
                "FIXP CLIENT9: message 1 evicted from retention before any connection wrote it");
    }
}
