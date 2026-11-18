package com.soliscode.market.session.fixp;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.fixp.RingFixpMessageStore.Geometry;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 design §3.4 (RTX-4): a message evicted before any connection wrote it is logged at
/// WARN with the configured session and its number. The test binding (slf4j-simple) writes to the
/// standard error stream, which the test captures.
@Tag("unit")
class FixpEvictionListenerTest {

    @Test
    @DisplayName("the default listener logs a WARN naming the session and the number, for unwritten messages only")
    void warns() {
        PrintStream standardError = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        UnsafeBuffer message = new UnsafeBuffer(new byte[16]);
        try (FixpMessageStore store = InMemoryFixpMessageStore.create("CLIENT9", FixpEvictionListener.warning(),
                new Geometry(1, RingFixpMessageStore.MIN_DATA_CAPACITY, 1), 0, 0)) {
            System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
            store.append(message, 0, 16, 0, 1);
            store.markWritten(1);
            store.append(message, 0, 16, 0, 2);
            store.append(message, 0, 16, 0, 3);
        } finally {
            System.setErr(standardError);
        }
        String log = captured.toString(StandardCharsets.UTF_8);
        assertThat(log).contains("WARN").contains(
                "FIXP CLIENT9: message 2 evicted from retention before any connection wrote it");
        assertThat(log).doesNotContain("message 1 evicted");
    }
}
