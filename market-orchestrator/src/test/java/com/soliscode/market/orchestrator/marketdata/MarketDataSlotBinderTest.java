/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.marketdata;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;
import com.soliscode.market.orchestrator.manifest.ArtifactSpec;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.HostSpec;
import com.soliscode.market.orchestrator.manifest.MarketDataSpec;
import com.soliscode.market.orchestrator.manifest.ObservabilitySpec;
import com.soliscode.market.orchestrator.manifest.RoleSpec;
import com.soliscode.market.orchestrator.manifest.SecretsSpec;
import com.soliscode.market.orchestrator.manifest.TopologyKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0266 — the coordinator keeps every slot of the market-data layer bound to a live process.
class MarketDataSlotBinderTest {

    private static final String REGION = "us-test";

    private final InMemoryStore store = new InMemoryStore();
    private final List<AuditRecord> audit = new ArrayList<>();
    private final Map<Integer, MarketDataSlotBinder.ProcessState> states = new HashMap<>();
    private DeploymentManifest manifest = manifest(3, 1);
    private final MarketDataSlotBinder binder = new MarketDataSlotBinder(store, new AuditMirror() {
        @Override
        public void append(final AuditRecord record) {
            audit.add(record);
        }

        @Override
        public List<AuditRecord> readAll() {
            return audit;
        }
    }, () -> Optional.of(manifest), (host, role) -> Optional.ofNullable(states.get(MarketDataSpec.processOf(role))));

    @Test
    @DisplayName("each slot is bound to the process of its number once it is ready")
    void eachSlotIsBoundToTheProcessOfItsNumberOnceItIsReady() {
        ready(0, 1, 2, 3);
        assertThat(binder.tick()).isEqualTo(3);
        assertThat(holders()).containsExactly(Map.entry(0, 0), Map.entry(1, 1), Map.entry(2, 2));
        assertThat(audit).hasSize(3)
            .allMatch(r -> "market-data-slot-bind".equals(r.preconditionSnapshot().get("kind")));
        assertThat(binder.tick()).as("nothing to do").isZero();
    }

    @Test
    @DisplayName("a process not yet ready gets no slot and the slot waits or goes to the spare")
    void aProcessNotYetReadyGetsNoSlotAndTheSlotWaitsOrGoesToTheSpare() {
        ready(0, 2, 3);
        binder.tick();
        assertThat(holders()).containsExactly(Map.entry(0, 0), Map.entry(1, 3), Map.entry(2, 2));
    }

    @Test
    @DisplayName("a lost holder is replaced by the spare")
    void aLostHolderIsReplacedByTheSpare() {
        ready(0, 1, 2, 3);
        binder.tick();
        states.put(1, new MarketDataSlotBinder.ProcessState(false, false, -1));
        assertThat(binder.tick()).isEqualTo(1);
        assertThat(holders()).containsEntry(1, 3);
        assertThat(audit.get(audit.size() - 1).preconditionSnapshot()).containsEntry("previousProcess", "1")
            .containsEntry("reason", "process 1 lost");
    }

    @Test
    @DisplayName("a restarted holder is lost too and comes back as the spare")
    void aRestartedHolderIsLostTooAndComesBackAsTheSpare() {
        ready(0, 1, 2, 3);
        binder.tick();
        states.put(0, new MarketDataSlotBinder.ProcessState(true, true, 9_000)); // a new pid
        binder.tick();
        assertThat(holders()).containsEntry(0, 3);
        states.put(3, new MarketDataSlotBinder.ProcessState(false, false, -1));
        binder.tick();
        assertThat(holders()).as("the restarted process is the spare now").containsEntry(0, 0);
    }

    @Test
    @DisplayName("a host lost loses its processes")
    void aHostLostLosesItsProcesses() {
        ready(0, 1, 2, 3);
        binder.tick();
        states.remove(2); // its agent cannot be reached
        binder.tick();
        assertThat(holders()).containsEntry(2, 3);
    }

    @Test
    @DisplayName("with no ready spare the slot stays unbound")
    void withNoReadySpareTheSlotStaysUnbound() {
        ready(0, 1, 2);
        binder.tick();
        states.put(2, new MarketDataSlotBinder.ProcessState(false, false, -1));
        assertThat(binder.tick()).isZero();
        assertThat(binder.slots().get(2).live()).isFalse();
    }

    @Test
    @DisplayName("a scale up binds the new slot and a scale down removes its binding")
    void aScaleUpBindsTheNewSlotAndAScaleDownRemovesItsBinding() {
        ready(0, 1, 2, 3, 4);
        binder.tick();
        manifest = manifest(4, 1);
        binder.tick();
        assertThat(holders()).containsEntry(3, 3).hasSize(4);
        manifest = manifest(3, 1);
        binder.tick();
        assertThat(holders()).hasSize(3).doesNotContainKey(3);
    }

    @Test
    @DisplayName("an operator binds a slot by hand but only an existing one")
    void anOperatorBindsASlotByHandButOnlyAnExistingOne() {
        ready(0, 1, 2, 3);
        binder.tick();
        assertThat(binder.bind(1, 3, "ops").process()).isEqualTo(3);
        assertThat(holders()).containsEntry(1, 3);
        assertThatThrownBy(() -> binder.bind(5, 3, "ops")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> binder.bind(1, 9, "ops")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the status lists each slot's holder, its host and whether it runs")
    void theStatusListsEachSlotsHolder() {
        assertThat(binder.slots()).as("nothing bound yet").containsExactly(
            new MarketDataSlotBinder.SlotStatus(0, -1, null, false),
            new MarketDataSlotBinder.SlotStatus(1, -1, null, false),
            new MarketDataSlotBinder.SlotStatus(2, -1, null, false));
        ready(0, 1, 2, 3);
        binder.tick();
        states.put(1, new MarketDataSlotBinder.ProcessState(false, false, -1));
        states.remove(2);
        assertThat(binder.slots()).containsExactly(
            new MarketDataSlotBinder.SlotStatus(0, 0, "host-1", true),
            new MarketDataSlotBinder.SlotStatus(1, 1, "host-2", false),
            new MarketDataSlotBinder.SlotStatus(2, 2, "host-1", false));
    }

    @Test
    @DisplayName("a slot held by a process the layer no longer has shows no holder")
    void aSlotHeldByARemovedProcessShowsNoHolder() {
        ready(0, 1, 2, 3);
        binder.tick();
        binder.bind(0, 3, "ops");
        manifest = manifest(3, 0);
        assertThat(binder.slots().get(0)).isEqualTo(new MarketDataSlotBinder.SlotStatus(0, -1, null, false));
    }

    @Test
    @DisplayName("without a manifest or a market-data layer there is nothing to bind or show")
    void withoutALayerThereIsNothingToBindOrShow() {
        ready(0, 1, 2, 3);
        manifest = manifest(3, 1).withMarketData(null);
        assertThat(binder.tick()).isZero();
        assertThat(binder.slots()).isEmpty();
        assertThat(store.readAll(REGION)).isEmpty();

        MarketDataSlotBinder noManifest = new MarketDataSlotBinder(store, binderAudit(), Optional::empty,
            (host, role) -> Optional.empty());
        assertThat(noManifest.tick()).isZero();
        assertThat(noManifest.slots()).isEmpty();
    }

    private AuditMirror binderAudit() {
        return new AuditMirror() {
            @Override
            public void append(final AuditRecord record) {
                audit.add(record);
            }

            @Override
            public List<AuditRecord> readAll() {
                return audit;
            }
        };
    }

    private void ready(final int... processes) {
        for (final int n : processes) {
            states.put(n, new MarketDataSlotBinder.ProcessState(true, true, 100 + n));
        }
    }

    private Map<Integer, Integer> holders() {
        Map<Integer, Integer> holders = new java.util.TreeMap<>();
        store.readAll(REGION).forEach((slot, b) -> holders.put(slot, b.binding().process()));
        return holders;
    }

    private static DeploymentManifest manifest(final int actives, final int spares) {
        return new DeploymentManifest(1, TopologyKind.C, REGION, new ArtifactSpec("/a.jar", "/o.yml"),
            List.of(new HostSpec("host-1", "10.0.0.1", List.of(RoleSpec.MARKET_DATA)),
                new HostSpec("host-2", "10.0.0.2", List.of(RoleSpec.MARKET_DATA))),
            new SecretsSpec(SecretsSpec.Source.FILE, "/tmp/secrets"), new ObservabilitySpec(15, null), null, 1,
            new MarketDataSpec(actives, spares));
    }

    /// A store in memory, revisions counting up.
    static final class InMemoryStore implements MarketDataSlotStore {
        private final Map<Integer, BindingWithRevision> bindings = new HashMap<>();
        private long revision;

        @Override
        public Map<Integer, BindingWithRevision> readAll(final String region) {
            return new HashMap<>(bindings);
        }

        @Override
        public Optional<Long> compareAndWrite(final String region, final MarketDataSlotBinding next,
                final long expectedModRevision) {
            BindingWithRevision current = bindings.get(next.slot());
            if ((current == null ? 0L : current.modRevision()) != expectedModRevision) {
                return Optional.empty();
            }
            revision++;
            bindings.put(next.slot(), new BindingWithRevision(next, revision));
            return Optional.of(revision);
        }

        @Override
        public void delete(final String region, final int slot) {
            bindings.remove(slot);
        }
    }
}
