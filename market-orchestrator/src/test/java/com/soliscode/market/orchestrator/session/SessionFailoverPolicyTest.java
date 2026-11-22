/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.session;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [SessionFailoverPolicy] + [SessionBindingStore]
/// using in-memory substitutes.
class SessionFailoverPolicyTest {

    private InMemorySessionBindingStore store;
    private InMemoryAuditMirror audit;
    private SessionFailoverPolicy policy;

    @BeforeEach
    void setUp() {
        store = new InMemorySessionBindingStore();
        audit = new InMemoryAuditMirror();
        policy = new SessionFailoverPolicy(store, audit);
    }

    @Test
    @DisplayName("initial bind writes through")
    void initialBindWritesThrough() {
        SessionBinding bound = policy.requestBind("us-east-prod", "host-1", "alice");
        assertThat(bound.region()).isEqualTo("us-east-prod");
        assertThat(bound.activeHostId()).isEqualTo("host-1");
        assertThat(bound.boundByOperator()).isEqualTo("alice");

        Optional<SessionBinding> current = policy.currentBinding("us-east-prod");
        assertThat(current).isPresent();
        assertThat(current.orElseThrow().activeHostId()).isEqualTo("host-1");
    }

    @Test
    @DisplayName("rebind overwrites under cas")
    void rebindOverwritesUnderCas() {
        policy.requestBind("us-east-prod", "host-1", "alice");
        SessionBinding rebound = policy.requestBind("us-east-prod", "host-2", "bob");
        assertThat(rebound.activeHostId()).isEqualTo("host-2");
        assertThat(rebound.boundByOperator()).isEqualTo("bob");
    }

    @Test
    @DisplayName("concurrent bind attempts resolved by cas")
    void concurrentBindAttemptsResolvedByCas() {
        policy.requestBind("us-east-prod", "host-1", "alice");

        // Simulate a stale CAS by mutating the store's revision between
        // read and write — our policy reads, then writes with that rev.
        // To force the conflict path, write directly with a higher rev.
        Optional<SessionBindingStore.BindingWithRevision> existing = store.read("us-east-prod");
        long currentRev = existing.orElseThrow().modRevision();
        store.compareAndWrite(
            new SessionBinding("us-east-prod", "host-3",
                System.currentTimeMillis(), "intruder"),
            currentRev);

        // Now policy.requestBind sees a different revision than its read
        // would have observed; the CAS should fail.
        store.setFailNextWrite(true);
        assertThatThrownBy(() -> policy.requestBind("us-east-prod", "host-2", "bob"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("SESSION_BIND_CONFLICT");
    }

    @Test
    @DisplayName("audit emitted on each bind")
    void auditEmittedOnEachBind() {
        policy.requestBind("us-east-prod", "host-1", "alice");
        policy.requestBind("us-east-prod", "host-2", "bob");
        policy.requestBind("us-west-prod", "host-w1", "carol");

        List<AuditRecord> records = audit.readAll();
        assertThat(records).hasSize(3);
        assertThat(records).extracting(AuditRecord::eventType)
            .containsOnly(AuditRecord.EventType.PHASE_TRANSITION);
        assertThat(records).extracting(AuditRecord::outcome)
            .containsOnly(AuditRecord.Outcome.OK);
        assertThat(records.get(0).preconditionSnapshot())
            .containsEntry("kind", "cold-spare-bind")
            .containsEntry("newActiveHost", "host-1");
    }

    @Test
    @DisplayName("unknown region returns empty binding")
    void unknownRegionReturnsEmptyBinding() {
        assertThat(policy.currentBinding("nope")).isEmpty();
    }

    @Test
    @DisplayName("on host lost rebinds to cold spare when configured")
    void onHostLostRebindsToColdSpareWhenConfigured() {
        // Build a policy that knows the cold-spare for us-east-prod is host-2
        SessionFailoverPolicy auto = new SessionFailoverPolicy(store, audit,
            region -> region.equals("us-east-prod")
                ? Optional.of("host-2") : Optional.empty());
        auto.requestBind("us-east-prod", "host-1", "alice");

        Optional<SessionBinding> rebound = auto.onHostLost("host-1", "us-east-prod");
        assertThat(rebound).isPresent();
        assertThat(rebound.orElseThrow().activeHostId()).isEqualTo("host-2");
        assertThat(rebound.orElseThrow().boundByOperator())
            .isEqualTo("policy:auto-session-failover");
    }

    @Test
    @DisplayName("on host lost no op when lost host not active")
    void onHostLostNoOpWhenLostHostNotActive() {
        SessionFailoverPolicy auto = new SessionFailoverPolicy(store, audit,
            region -> Optional.of("host-2"));
        auto.requestBind("us-east-prod", "host-1", "alice");

        // host-3 lost — not the active; should no-op
        assertThat(auto.onHostLost("host-3", "us-east-prod")).isEmpty();
    }

    @Test
    @DisplayName("on host lost no op when no cold spare configured")
    void onHostLostNoOpWhenNoColdSpareConfigured() {
        SessionFailoverPolicy auto = new SessionFailoverPolicy(store, audit,
            region -> Optional.empty());
        auto.requestBind("us-east-prod", "host-1", "alice");

        assertThat(auto.onHostLost("host-1", "us-east-prod")).isEmpty();
    }

    /// In-memory MigrationStore-style substitute for SessionBindingStore.
    /// Supports `setFailNextWrite(true)` to simulate CAS conflicts the
    /// policy will surface.
    private static final class InMemorySessionBindingStore implements SessionBindingStore {
        private final Object lock = new Object();
        private final AtomicLong rev = new AtomicLong(0);
        private final Map<String, BindingWithRevision> bindings = new HashMap<>();
        private boolean failNextWrite = false;

        void setFailNextWrite(final boolean fail) { this.failNextWrite = fail; }

        @Override
        public Optional<BindingWithRevision> read(final String region) {
            synchronized (lock) {
                return Optional.ofNullable(bindings.get(region));
            }
        }

        @Override
        public Optional<Long> compareAndWrite(final SessionBinding next, final long expectedModRevision) {
            synchronized (lock) {
                if (failNextWrite) {
                    failNextWrite = false;
                    return Optional.empty();
                }
                BindingWithRevision existing = bindings.get(next.region());
                long currentRev = existing == null ? 0 : existing.modRevision();
                if (currentRev != expectedModRevision) {
                    return Optional.empty();
                }
                long newRev = rev.incrementAndGet();
                bindings.put(next.region(), new BindingWithRevision(next, newRev));
                return Optional.of(newRev);
            }
        }

        @Override
        public void deleteForTest(final String region) {
            synchronized (lock) { bindings.remove(region); }
        }
    }

    private static final class InMemoryAuditMirror implements AuditMirror {
        private final List<AuditRecord> records = Collections.synchronizedList(new ArrayList<>());
        @Override public void append(final AuditRecord record) { records.add(record); }
        @Override public List<AuditRecord> readAll() {
            synchronized (records) { return List.copyOf(records); }
        }
    }
}
