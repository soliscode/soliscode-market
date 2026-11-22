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

import com.soliscode.market.orchestrator.deploy.DeployStateStore;
import com.soliscode.market.orchestrator.deploy.DeployStepRecord;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Txn;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.GetOption;
import io.etcd.jetcd.options.PutOption;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Etcd-backed store for per-process deploy state during a rolling deploy.
///
/// Keys live under
/// `/market/orchestrator/deploys/<deployId>/state/<processId>`. Per-record
/// updates use CAS on `modRevision`; the coordinator drives the state
/// machine one transition at a time, ensuring two coordinators racing the
/// same deploy cannot both advance.
///
/// Per F-036 design §2 and §3.2.
public final class EtcdDeployStateStore implements DeployStateStore {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdDeployStateStore.class);

    private final Client client;
    private final String keyPrefix;
    private final ObjectMapper mapper;

    /// Creates a store persisting deploy step records under an etcd key prefix.
    ///
    /// @param clientArg the jetcd client
    /// @param keyPrefixArg the etcd key prefix, e.g.
    ///   `/market/orchestrator/deploys/`. The store appends
    ///   `<deployId>/state/<processId>` per record.
    public EtcdDeployStateStore(final Client clientArg, final String keyPrefixArg) {
        if (!keyPrefixArg.endsWith("/")) {
            throw new IllegalArgumentException("keyPrefix must end with '/' — got " + keyPrefixArg);
        }
        this.client = clientArg;
        this.keyPrefix = keyPrefixArg;
        this.mapper = new ObjectMapper();
    }

    /// Reads one step record by `deployId` + `processId`.
    @Override
    public Optional<StepWithRevision> read(final String deployId, final String processId) {
        ByteSequence key = keyFor(deployId, processId);
        try {
            GetResponse resp = client.getKVClient().get(key).get(5, TimeUnit.SECONDS);
            if (resp.getKvs().isEmpty()) {
                return Optional.empty();
            }
            KeyValue kv = resp.getKvs().get(0);
            DeployStepRecord record = mapper.readValue(
                kv.getValue().getBytes(), DeployStepRecord.class);
            return Optional.of(new StepWithRevision(record, kv.getModRevision()));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading deploy step", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading deploy step", e);
        }
    }

    /// Reads every step record belonging to a deploy. Used by the
    /// coordinator on startup to resume an in-flight deploy.
    @Override
    public List<DeployStepRecord> readAll(final String deployId) {
        String prefix = keyPrefix + deployId + "/state/";
        ByteSequence start = ByteSequence.from(prefix, StandardCharsets.UTF_8);
        GetOption opt = GetOption.builder().isPrefix(true).build();
        try {
            GetResponse resp = client.getKVClient().get(start, opt).get(5, TimeUnit.SECONDS);
            List<DeployStepRecord> out = new ArrayList<>(resp.getKvs().size());
            for (final KeyValue kv : resp.getKvs()) {
                out.add(mapper.readValue(kv.getValue().getBytes(), DeployStepRecord.class));
            }
            return out;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading deploy steps", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading deploy steps", e);
        }
    }

    /// CAS-write a step record. `expectedModRevision == 0` creates the
    /// record; otherwise updates only if the current revision matches.
    @Override
    public Optional<Long> compareAndWrite(final DeployStepRecord next, final long expectedModRevision) {
        ByteSequence key = keyFor(next.deployId(), next.processId());
        try {
            byte[] body = mapper.writeValueAsBytes(next);
            ByteSequence value = ByteSequence.from(body);
            Txn txn = client.getKVClient().txn()
                .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.modRevision(expectedModRevision)))
                .Then(Op.put(key, value, PutOption.DEFAULT));
            TxnResponse resp = txn.commit().get(5, TimeUnit.SECONDS);
            if (!resp.isSucceeded()) {
                return Optional.empty();
            }
            long newRev = resp.getHeader().getRevision();
            LOG.debug("Deploy step CAS write: deploy={} process={} state={} rev={}",
                next.deployId(), next.processId(), next.state(), newRev);
            return Optional.of(newRev);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted writing deploy step", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed writing deploy step", e);
        }
    }

    /// Lists every deploy id currently present in the store. Implemented
    /// by scanning keys under `keyPrefix` and parsing out the deploy-id
    /// segment of each key.
    @Override
    public List<String> listDeployIds() {
        ByteSequence start = ByteSequence.from(keyPrefix, StandardCharsets.UTF_8);
        GetOption opt = GetOption.builder().isPrefix(true).build();
        try {
            GetResponse resp = client.getKVClient().get(start, opt).get(5, TimeUnit.SECONDS);
            java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
            for (final KeyValue kv : resp.getKvs()) {
                String key = kv.getKey().toString(StandardCharsets.UTF_8);
                if (!key.startsWith(keyPrefix)) {
                    continue;
                }
                String suffix = key.substring(keyPrefix.length());
                int slash = suffix.indexOf('/');
                if (slash > 0) {
                    ids.add(suffix.substring(0, slash));
                }
            }
            return new ArrayList<>(ids);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted listing deploy ids", e);
        } catch (final ExecutionException | TimeoutException e) {
            throw new EtcdStoreException("failed listing deploy ids", e);
        }
    }

    /// Test-only: removes every key for a deploy.
    @Override
    public void deleteForTest(final String deployId) {
        String prefix = keyPrefix + deployId + "/";
        try {
            client.getKVClient().delete(
                ByteSequence.from(prefix, StandardCharsets.UTF_8),
                io.etcd.jetcd.options.DeleteOption.builder().isPrefix(true).build())
                .get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("delete for test failed: {}", e.getMessage());
        }
    }

    private ByteSequence keyFor(final String deployId, final String processId) {
        return ByteSequence.from(
            keyPrefix + deployId + "/state/" + processId,
            StandardCharsets.UTF_8);
    }

}
