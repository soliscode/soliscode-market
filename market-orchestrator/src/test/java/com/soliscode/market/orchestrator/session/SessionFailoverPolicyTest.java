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

    @Test
    @DisplayName("T-0522: each gateway has its own binding, and a stale one is replaced at a deploy")
    void eachGatewayHasItsOwnBindingAndAStaleOneIsReplaced() {
        InMemorySessionBindingStore gateways = new InMemorySessionBindingStore();
        SessionFailoverPolicy perGateway = new SessionFailoverPolicy(gateways, new InMemoryAuditMirror(),
            region -> Optional.empty());
        perGateway.requestBind("r", 1, "host-1", "alice");
        perGateway.requestBind("r", 2, "host-2", "alice");
        assertThat(perGateway.currentBinding("r", 1)).map(SessionBinding::activeHostId).contains("host-1");
        assertThat(perGateway.currentBinding("r", 2)).map(SessionBinding::activeHostId).contains("host-2");
        assertThat(perGateway.currentBinding("r")).as("gateway 1's is the region's").map(SessionBinding::activeHostId)
            .contains("host-1");

        assertThat(perGateway.replaceIfStale("r", 2, java.util.Set.of("host-2", "host-4"), "host-2"))
            .as("a binding that names one of the gateway's hosts is left").isFalse();
        assertThat(perGateway.replaceIfStale("r", 2, java.util.Set.of("host-3", "host-4"), "host-3"))
            .as("host-2 is no longer one of gateway 2's hosts").isTrue();
        assertThat(perGateway.currentBinding("r", 2)).map(SessionBinding::activeHostId).contains("host-3");
        assertThat(perGateway.replaceIfStale("r", 3, java.util.Set.of("host-5"), "host-5"))
            .as("no binding yet: nothing to replace").isFalse();

        // At a manifest's apply: gateway 2's spare host moved from host-3 to host-6, its active is host-4.
        com.soliscode.market.orchestrator.manifest.DeploymentManifest manifest =
            new com.soliscode.market.orchestrator.manifest.DeploymentManifest(1,
                com.soliscode.market.orchestrator.manifest.TopologyKind.D, "r",
                new com.soliscode.market.orchestrator.manifest.ArtifactSpec("a.jar", "o.yml"), List.of(
                    host("host-1", null, com.soliscode.market.orchestrator.manifest.RoleSpec.SESSION_ACTIVE),
                    host("host-4", 2, com.soliscode.market.orchestrator.manifest.RoleSpec.SESSION_ACTIVE),
                    host("host-6", 2, com.soliscode.market.orchestrator.manifest.RoleSpec.SESSION_COLD_SPARE),
                    host("host-7", null, com.soliscode.market.orchestrator.manifest.RoleSpec.ETCD)),
                new com.soliscode.market.orchestrator.manifest.SecretsSpec(
                    com.soliscode.market.orchestrator.manifest.SecretsSpec.Source.FILE, "/tmp/s"),
                new com.soliscode.market.orchestrator.manifest.ObservabilitySpec(15, null));
        perGateway.replaceStaleBindings(manifest);
        assertThat(perGateway.currentBinding("r", 2)).as("host-3 is gone: gateway 2's active")
            .map(SessionBinding::activeHostId).contains("host-4");
        assertThat(perGateway.currentBinding("r", 1)).as("gateway 1's names its active already")
            .map(SessionBinding::activeHostId).contains("host-1");
    }

    private static com.soliscode.market.orchestrator.manifest.HostSpec host(final String id,
            final @org.jspecify.annotations.Nullable Integer gateway,
            final com.soliscode.market.orchestrator.manifest.RoleSpec role) {
        return new com.soliscode.market.orchestrator.manifest.HostSpec(id, "10.0.0.1", List.of(role), gateway);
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
        public Optional<BindingWithRevision> read(final String region, final int gateway) {
            synchronized (lock) {
                return Optional.ofNullable(bindings.get(region + "/" + gateway));
            }
        }

        @Override
        public Optional<Long> compareAndWrite(final SessionBinding next, final long expectedModRevision,
                final int gateway) {
            synchronized (lock) {
                if (failNextWrite) {
                    failNextWrite = false;
                    return Optional.empty();
                }
                BindingWithRevision existing = bindings.get(next.region() + "/" + gateway);
                long currentRev = existing == null ? 0 : existing.modRevision();
                if (currentRev != expectedModRevision) {
                    return Optional.empty();
                }
                long newRev = rev.incrementAndGet();
                bindings.put(next.region() + "/" + gateway, new BindingWithRevision(next, newRev));
                return Optional.of(newRev);
            }
        }

        @Override
        public void deleteForTest(final String region) {
            synchronized (lock) { bindings.remove(region + "/1"); }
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
