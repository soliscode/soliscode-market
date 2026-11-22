/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.etcd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.host.HostStateReport;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.lease.LeaseGrantResponse;
import io.etcd.jetcd.options.GetOption;
import io.etcd.jetcd.options.PutOption;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Etcd-backed store for per-host agent reports.
///
/// Each host's report lives at `/market/orchestrator/hosts/<hostId>`
/// with a TTL equal to `2 × agent-report-interval-seconds`. The agent
/// republishes every `agent-report-interval-seconds`, refreshing the
/// lease; if the agent crashes the key TTLs out and the coordinator
/// detects host loss.
///
/// Unlike the deploy / migration stores, this one does **not** use CAS:
/// agents are the sole writers of their own report keys; the coordinator
/// only reads. Last-write-wins by the agent is the correct semantic.
public final class EtcdHostStateStore implements com.soliscode.market.orchestrator.host.HostStateStore {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdHostStateStore.class);

    private final Client client;
    private final String keyPrefix;
    private final long ttlSeconds;
    private final ObjectMapper mapper;

    /// Creates a host-state store publishing self-reports under an etcd key prefix.
    ///
    /// @param clientArg the jetcd client
    /// @param keyPrefixArg the etcd key prefix for host reports (must end with `/`)
    /// @param ttlSecondsArg the lease TTL in seconds applied to report keys (must be positive)
    public EtcdHostStateStore(final Client clientArg, final String keyPrefixArg, final long ttlSecondsArg) {
        if (!keyPrefixArg.endsWith("/")) {
            throw new IllegalArgumentException("keyPrefix must end with '/' — got " + keyPrefixArg);
        }
        if (ttlSecondsArg <= 0) {
            throw new IllegalArgumentException("ttlSeconds must be positive");
        }
        this.client = clientArg;
        this.keyPrefix = keyPrefixArg;
        this.ttlSeconds = ttlSecondsArg;
        this.mapper = new ObjectMapper();
    }

    /// Agent-side: publish this host's current report. Allocates a fresh
    /// etcd lease per publish so the key auto-expires if the agent stops
    /// reporting. This is the simplest model — a single-lease-per-agent
    /// optimisation is possible but unnecessary at 2 s cadence.
    @Override
    public void publish(final HostStateReport report) {
        try {
            LeaseGrantResponse grant = client.getLeaseClient()
                .grant(ttlSeconds).get(5, TimeUnit.SECONDS);
            byte[] body = mapper.writeValueAsBytes(report);
            client.getKVClient().put(
                ByteSequence.from(keyPrefix + report.hostId(), StandardCharsets.UTF_8),
                ByteSequence.from(body),
                PutOption.builder().withLeaseId(grant.getID()).build())
                .get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted publishing host report", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed publishing host report", e);
        }
    }

    /// Reads one host's most recent report. Empty if the host has never
    /// reported or its report has TTL'd out.
    @Override
    public Optional<HostStateReport> read(final String hostId) {
        try {
            GetResponse resp = client.getKVClient().get(
                ByteSequence.from(keyPrefix + hostId, StandardCharsets.UTF_8))
                .get(5, TimeUnit.SECONDS);
            if (resp.getKvs().isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(mapper.readValue(
                resp.getKvs().get(0).getValue().getBytes(), HostStateReport.class));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading host report", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading host report", e);
        }
    }

    /// Reads every currently-live host report. Used by the coordinator's
    /// status command.
    @Override
    public List<HostStateReport> readAll() {
        try {
            GetResponse resp = client.getKVClient().get(
                ByteSequence.from(keyPrefix, StandardCharsets.UTF_8),
                GetOption.builder().isPrefix(true).build())
                .get(5, TimeUnit.SECONDS);
            List<HostStateReport> out = new ArrayList<>(resp.getKvs().size());
            for (final KeyValue kv : resp.getKvs()) {
                out.add(mapper.readValue(kv.getValue().getBytes(), HostStateReport.class));
            }
            return out;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading host reports", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading host reports", e);
        }
    }

    /// Test-only: removes every host key under the prefix.
    public void deleteAllForTest() {
        try {
            client.getKVClient().delete(
                ByteSequence.from(keyPrefix, StandardCharsets.UTF_8),
                io.etcd.jetcd.options.DeleteOption.builder().isPrefix(true).build())
                .get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("delete for test failed: {}", e.getMessage());
        }
    }
}
