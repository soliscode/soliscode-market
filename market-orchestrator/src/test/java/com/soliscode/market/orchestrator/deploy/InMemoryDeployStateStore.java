/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/// Spike-scope substitute for `EtcdDeployStateStore` — mirrors the
/// `InMemoryHandoffStore` pattern from T-0081.
final class InMemoryDeployStateStore implements DeployStateStore {

    private final Object lock = new Object();
    private final AtomicLong revisionCounter = new AtomicLong(0);
    private final Map<String, Map<String, StepWithRevision>> byDeploy = new HashMap<>();

    @Override
    public Optional<StepWithRevision> read(final String deployId, final String processId) {
        synchronized (lock) {
            Map<String, StepWithRevision> deploy = byDeploy.get(deployId);
            if (deploy == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(deploy.get(processId));
        }
    }

    @Override
    public List<DeployStepRecord> readAll(final String deployId) {
        synchronized (lock) {
            Map<String, StepWithRevision> deploy = byDeploy.get(deployId);
            if (deploy == null) {
                return List.of();
            }
            List<DeployStepRecord> out = new ArrayList<>(deploy.size());
            for (final StepWithRevision swr : deploy.values()) {
                out.add(swr.record());
            }
            return out;
        }
    }

    @Override
    public Optional<Long> compareAndWrite(final DeployStepRecord next, final long expectedModRevision) {
        synchronized (lock) {
            Map<String, StepWithRevision> deploy = byDeploy.computeIfAbsent(
                next.deployId(), k -> new HashMap<>());
            StepWithRevision existing = deploy.get(next.processId());
            long currentRev = existing == null ? 0 : existing.modRevision();
            if (currentRev != expectedModRevision) {
                return Optional.empty();
            }
            long newRev = revisionCounter.incrementAndGet();
            deploy.put(next.processId(), new StepWithRevision(next, newRev));
            return Optional.of(newRev);
        }
    }

    @Override
    public List<String> listDeployIds() {
        synchronized (lock) {
            return new ArrayList<>(byDeploy.keySet());
        }
    }

    @Override
    public void deleteForTest(final String deployId) {
        synchronized (lock) {
            byDeploy.remove(deployId);
        }
    }
}
