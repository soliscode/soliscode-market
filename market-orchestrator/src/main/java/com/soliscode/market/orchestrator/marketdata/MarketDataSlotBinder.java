/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.marketdata;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;
import com.soliscode.market.orchestrator.manifest.DeploymentManifest;
import com.soliscode.market.orchestrator.manifest.MarketDataSpec;

/// T-0266 — the coordinator's side of the market-data layer ([MarketDataSpec]): it keeps every slot
/// bound to a live market-data process.
///
/// At each [#tick] (the coordinator runs one a second while it is active):
///
/// - A slot whose holder is lost is rebound: its process stopped (the agent reports it not
///   running, or cannot be reached: its host is lost), restarted (its pid is not the one it was
///   bound with), or no longer one of the layer's.
/// - A slot unbound (a new layer, a slot added by a scale-up, a lost holder) is bound to a free
///   process: one that holds no slot and is ready (it has every shard's books), the process of the
///   slot's own number first, then the lowest. A lost holder is not given a slot in the same tick:
///   a restarted process becomes a spare.
/// - A binding of a slot the layer no longer has (a scale-down) is removed.
///
/// Each binding written is an audit record (`kind=market-data-slot-bind`). An operator binds a slot
/// by hand with [#bind]. Every write is a compare-and-set, so two coordinators never both win.
public final class MarketDataSlotBinder {

    /// What the coordinator knows of a supervised process, from its agent.
    ///
    /// @param running whether it runs
    /// @param ready whether it is ready (its readiness file exists)
    /// @param pid its pid, -1 if not running
    public record ProcessState(boolean running, boolean ready, long pid) {
    }

    /// Reads a process's state from its host's agent.
    @FunctionalInterface
    public interface ProcessView {

        /// The state of a process.
        ///
        /// @param hostId its host
        /// @param role its supervised role
        /// @return its state, or empty if the agent cannot be reached (the host is lost)
        Optional<ProcessState> state(String hostId, String role);
    }

    /// A slot and its holder, for the coordinator's status.
    ///
    /// @param slot the slot
    /// @param process the holder's number, or -1
    /// @param host the holder's host, or `null`
    /// @param live whether the holder is running
    public record SlotStatus(int slot, int process, @Nullable String host, boolean live) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataSlotBinder.class);
    private static final String POLICY = "policy:market-data-slot-failover";

    private final MarketDataSlotStore store;
    private final AuditMirror audit;
    private final Supplier<Optional<DeploymentManifest>> manifest;
    private final ProcessView view;
    private final Set<Integer> unservedLogged = new HashSet<>();

    /// Creates the binder.
    ///
    /// @param storeArg the slot bindings
    /// @param auditArg where each binding is recorded
    /// @param manifestArg the current manifest
    /// @param viewArg the processes' states
    public MarketDataSlotBinder(final MarketDataSlotStore storeArg, final AuditMirror auditArg,
            final Supplier<Optional<DeploymentManifest>> manifestArg, final ProcessView viewArg) {
        this.store = storeArg;
        this.audit = auditArg;
        this.manifest = manifestArg;
        this.view = viewArg;
    }

    /// Keeps every slot bound to a live process. Does nothing without a market-data layer.
    ///
    /// @return the slots bound by this tick
    public synchronized int tick() {
        Optional<DeploymentManifest> current = manifest.get();
        if (current.isEmpty() || current.get().marketData() == null) {
            return 0;
        }
        DeploymentManifest m = current.get();
        MarketDataSpec layer = Objects.requireNonNull(m.marketData());
        List<MarketDataSpec.LayerProcess> processes = MarketDataSpec.processes(m);
        int processCount = processes.size();
        Map<Integer, ProcessState> states = readStates(processes);
        Map<Integer, MarketDataSlotStore.BindingWithRevision> bindings = store.readAll(m.region());
        removeDroppedSlots(m.region(), bindings, layer.actives());
        Set<Integer> holders = new HashSet<>();
        for (final MarketDataSlotStore.BindingWithRevision binding : bindings.values()) {
            if (holds(binding.binding(), processCount, states)) {
                holders.add(binding.binding().process());
            }
        }
        // A lost holder does not take its slot straight back (a restart): another process does.
        Set<Integer> lost = new HashSet<>();
        List<Integer> open = openSlots(layer.actives(), bindings, processCount, states, lost);
        Map<Integer, Integer> chosenFor = ownProcesses(open, processCount, states, holders, lost);
        int bound = 0;
        for (final int slot : open) {
            if (bindOpenSlot(m.region(), slot, bindings.get(slot), chosenFor.get(slot), processCount, states,
                    holders, lost)) {
                bound++;
            }
        }
        return bound;
    }

    private Map<Integer, ProcessState> readStates(final List<MarketDataSpec.LayerProcess> processes) {
        Map<Integer, ProcessState> states = new HashMap<>();
        for (final MarketDataSpec.LayerProcess process : processes) {
            view.state(process.host().id(), process.role()).ifPresent(state -> states.put(process.number(), state));
        }
        return states;
    }

    /// Removes the bindings of slots the layer no longer has (a scale-down).
    private void removeDroppedSlots(final String region,
            final Map<Integer, MarketDataSlotStore.BindingWithRevision> bindings, final int actives) {
        for (final int slot : List.copyOf(bindings.keySet())) {
            if (slot >= actives) {
                store.delete(region, slot);
                bindings.remove(slot);
                LOG.info("Market-data slot {} removed: the layer has {} slots", slot, actives);
            }
        }
    }

    /// The slots with no live holder, in order; each lost holder is added to `lost`.
    private static List<Integer> openSlots(final int actives,
            final Map<Integer, MarketDataSlotStore.BindingWithRevision> bindings, final int processCount,
            final Map<Integer, ProcessState> states, final Set<Integer> lost) {
        List<Integer> open = new ArrayList<>();
        for (int slot = 0; slot < actives; slot++) {
            MarketDataSlotStore.BindingWithRevision existing = bindings.get(slot);
            if (existing == null || !holds(existing.binding(), processCount, states)) {
                open.add(slot);
                if (existing != null) {
                    lost.add(existing.binding().process());
                }
            }
        }
        return open;
    }

    /// Each open slot to its own process first, where that process is free; each one chosen is
    /// added to `holders`.
    private static Map<Integer, Integer> ownProcesses(final List<Integer> open, final int processCount,
            final Map<Integer, ProcessState> states, final Set<Integer> holders, final Set<Integer> lost) {
        Map<Integer, Integer> chosenFor = new HashMap<>();
        for (final int slot : open) {
            if (slot < processCount && !lost.contains(slot) && free(slot, states, holders)) {
                chosenFor.put(slot, slot);
                holders.add(slot);
            }
        }
        return chosenFor;
    }

    /// Binds an open slot to its own process, or else to the lowest free one.
    ///
    /// @return whether a binding was written
    private boolean bindOpenSlot(final String region, final int slot,
            final MarketDataSlotStore.@Nullable BindingWithRevision existing, final @Nullable Integer own,
            final int processCount, final Map<Integer, ProcessState> states, final Set<Integer> holders,
            final Set<Integer> lost) {
        int chosen = own != null ? own : choose(processCount, states, holders, lost);
        if (chosen < 0) {
            if (unservedLogged.add(slot)) {
                LOG.warn("Market-data slot {} has no live holder and no ready spare to take it", slot);
            }
            return false;
        }
        unservedLogged.remove(slot);
        String reason = existing == null ? "unbound" : "process " + existing.binding().process() + " lost";
        holders.add(chosen);
        long pid = Objects.requireNonNull(states.get(chosen)).pid();
        return write(region, slot, chosen, pid, POLICY, existing, reason);
    }

    /// Binds a slot to a process by hand.
    ///
    /// @param slot the slot
    /// @param process the process's number
    /// @param operator the operator
    /// @return the binding written
    /// @throws IllegalArgumentException if the layer has no such slot or process
    /// @throws IllegalStateException if another write came first
    public synchronized MarketDataSlotBinding bind(final int slot, final int process, final String operator) {
        DeploymentManifest m = manifest.get().orElseThrow(() -> new IllegalStateException("no manifest"));
        MarketDataSpec layer = m.marketData();
        if (layer == null) {
            throw new IllegalArgumentException("the manifest has no market-data layer");
        }
        if (slot < 0 || slot >= layer.actives()) {
            throw new IllegalArgumentException("the layer has slots 0 to " + (layer.actives() - 1) + "; got " + slot);
        }
        MarketDataSpec.LayerProcess target = MarketDataSpec.processes(m).stream().filter(p -> p.number() == process)
            .findFirst().orElseThrow(() -> new IllegalArgumentException("the layer has no market-data process "
                + process));
        long pid = view.state(target.host().id(), target.role()).map(ProcessState::pid).orElse(0L);
        MarketDataSlotStore.BindingWithRevision existing = store.readAll(m.region()).get(slot);
        if (!write(m.region(), slot, process, pid, operator, existing, "operator")) {
            throw new IllegalStateException("MARKET_DATA_BIND_CONFLICT — slot " + slot
                + " was written concurrently; read it and retry");
        }
        return Objects.requireNonNull(store.readAll(m.region()).get(slot)).binding();
    }

    /// Every slot and its holder.
    ///
    /// @return the slots, in order; empty without a market-data layer
    public List<SlotStatus> slots() {
        Optional<DeploymentManifest> current = manifest.get();
        if (current.isEmpty() || current.get().marketData() == null) {
            return List.of();
        }
        DeploymentManifest m = current.get();
        List<MarketDataSpec.LayerProcess> processes = MarketDataSpec.processes(m);
        Map<Integer, MarketDataSlotStore.BindingWithRevision> bindings = store.readAll(m.region());
        List<SlotStatus> slots = new ArrayList<>();
        for (int slot = 0; slot < Objects.requireNonNull(m.marketData()).actives(); slot++) {
            MarketDataSlotStore.BindingWithRevision binding = bindings.get(slot);
            if (binding == null || binding.binding().process() >= processes.size()) {
                slots.add(new SlotStatus(slot, -1, null, false));
                continue;
            }
            MarketDataSpec.LayerProcess holder = processes.get(binding.binding().process());
            boolean live = view.state(holder.host().id(), holder.role()).map(ProcessState::running).orElse(false);
            slots.add(new SlotStatus(slot, holder.number(), holder.host().id(), live));
        }
        return slots;
    }

    /// Whether a binding's process still holds its slot: one of the layer's, running, and not
    /// restarted since it was bound.
    private static boolean holds(final MarketDataSlotBinding binding, final int processCount,
            final Map<Integer, ProcessState> states) {
        if (binding.process() >= processCount) {
            return false;
        }
        ProcessState state = states.get(binding.process());
        if (state == null || !state.running()) {
            return false;
        }
        return binding.pid() <= 0 || state.pid() == binding.pid();
    }

    /// The lowest ready process that holds no slot and was not just lost.
    private static int choose(final int processCount, final Map<Integer, ProcessState> states,
            final Set<Integer> holders, final Set<Integer> lost) {
        for (int n = 0; n < processCount; n++) {
            if (!lost.contains(n) && free(n, states, holders)) {
                return n;
            }
        }
        return -1;
    }

    private static boolean free(final int n, final Map<Integer, ProcessState> states, final Set<Integer> holders) {
        ProcessState state = states.get(n);
        return state != null && state.running() && state.ready() && !holders.contains(n);
    }

    private boolean write(final String region, final int slot, final int process, final long pid, final String by,
            final MarketDataSlotStore.@Nullable BindingWithRevision existing, final String reason) {
        long now = System.currentTimeMillis();
        MarketDataSlotBinding next = new MarketDataSlotBinding(slot, process, pid, now, by);
        Optional<Long> written = store.compareAndWrite(region, next, existing == null ? 0L : existing.modRevision());
        Map<String, String> snapshot = new HashMap<>();
        snapshot.put("kind", "market-data-slot-bind");
        snapshot.put("region", region);
        snapshot.put("slot", Integer.toString(slot));
        snapshot.put("process", Integer.toString(process));
        snapshot.put("previousProcess", existing == null ? "none" : Integer.toString(existing.binding().process()));
        snapshot.put("reason", reason);
        audit.append(new AuditRecord(System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8),
            AuditRecord.EventType.PHASE_TRANSITION, by, snapshot,
            "market-data slot " + slot + " of region " + region + " → process " + process,
            written.isPresent() ? AuditRecord.Outcome.OK : AuditRecord.Outcome.FAILED,
            written.isPresent() ? null : "CAS conflict — another coordinator wrote the slot concurrently", now));
        if (written.isPresent()) {
            LOG.info("Market-data slot {} → process {} ({}; by {})", slot, process, reason, by);
        }
        return written.isPresent();
    }
}
