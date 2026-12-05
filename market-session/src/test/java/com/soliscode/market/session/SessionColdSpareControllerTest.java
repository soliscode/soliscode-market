/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 (Feature 036 §7.2) — the cold-spare session binds its FIX acceptor when, and only when,
/// the active binding names its host.
@Tag("unit")
class SessionColdSpareControllerTest {

    private final FakeSource source = new FakeSource();
    private final AtomicInteger binds = new AtomicInteger();
    private final SessionColdSpareController controller =
            new SessionColdSpareController("host-2", source, binds::incrementAndGet);

    @Test
    @DisplayName("it stays unbound while another host is active or none is")
    void itStaysUnboundWhileAnotherHostIsActiveOrNoneIs() {
        controller.start();

        source.deliver(null);
        source.deliver("host-1");

        assertThat(binds).hasValue(0);
        assertThat(controller.isBound()).isFalse();
        assertThat(controller.activeHost()).isEqualTo("host-1");
    }

    @Test
    @DisplayName("it binds when its host is named once even if the binding flaps")
    void itBindsWhenItsHostIsNamedOnceEvenIfTheBindingFlaps() {
        controller.start();

        source.deliver("host-2");
        source.deliver("host-1");
        source.deliver("host-2");

        assertThat(binds).hasValue(1);
        assertThat(controller.isBound()).isTrue();
    }

    @Test
    @DisplayName("it binds at start if its host is already named")
    void itBindsAtStartIfItsHostIsAlreadyNamed() {
        source.current = "host-2";

        controller.start();

        assertThat(binds).hasValue(1);
    }

    @Test
    @DisplayName("T-0522: a process that may start the deployment creates the binding only if none exists")
    void theFirstStartCreatesTheBindingOnlyIfNoneExists() {
        SessionColdSpareController first = new SessionColdSpareController("host-2", source, () -> {
            binds.incrementAndGet();
            return true;
        }, true);
        first.start();
        assertThat(source.created).isEqualTo(1);
        assertThat(binds).as("the binding it created names it").hasValue(1);

        FakeSource taken = new FakeSource();
        taken.current = "host-3"; // a takeover named host-3 before this old active started again
        AtomicInteger oldBinds = new AtomicInteger();
        new SessionColdSpareController("host-2", taken, () -> {
            oldBinds.incrementAndGet();
            return true;
        }, true).start();
        assertThat(taken.current).as("an existing binding is not changed").isEqualTo("host-3");
        assertThat(oldBinds).as("the old active waits as a spare").hasValue(0);
    }

    @Test
    @DisplayName("T-0522: a takeover that finds the binding moved before its epochs stays unbound, and tries again "
            + "when named")
    void aTakeoverThatIsNoLongerNamedWaits() {
        AtomicInteger attempts = new AtomicInteger();
        SessionColdSpareController spare = new SessionColdSpareController("host-2", source,
                () -> attempts.incrementAndGet() > 1, false);
        spare.start();

        source.deliver("host-2");
        assertThat(spare.isBound()).as("the binding moved before the epochs: not bound").isFalse();
        source.deliver("host-2");
        assertThat(spare.isBound()).isTrue();
        assertThat(attempts).hasValue(2);
    }

    @Test
    @DisplayName("closing stops the watch")
    void closingStopsTheWatch() {
        controller.start();
        controller.close();

        assertThat(source.closed).isTrue();
    }

    private static final class FakeSource implements SessionBindingSource {
        private @Nullable Consumer<@Nullable String> listener;
        private @Nullable String current;
        private boolean closed;
        private int created;

        @Override
        public void watch(final Consumer<@Nullable String> listenerArg) {
            listener = listenerArg;
            listenerArg.accept(current);
        }

        void deliver(final @Nullable String activeHostId) {
            Consumer<@Nullable String> l = listener;
            assertThat(l).isNotNull();
            l.accept(activeHostId);
        }

        @Override
        public @Nullable String read() {
            return current;
        }

        @Override
        public void createIfAbsent(final String hostId) {
            if (current == null) {
                current = hostId;
            }
            created++;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
