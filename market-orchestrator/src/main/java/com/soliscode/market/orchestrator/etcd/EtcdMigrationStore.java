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

import com.soliscode.market.orchestrator.migration.MigrationRecord;
import com.soliscode.market.orchestrator.migration.MigrationStore;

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

/// Etcd-backed store for in-flight instrument migrations per ADR-028.
///
/// One record per migrating instrument at
/// `/market/orchestrator/migrations/<instrumentId>`. Persistent (no
/// TTL) — when a migration completes (`DONE`) or aborts (`ABORTED`)
/// the record is left in place for the audit trail and the orchestrator's
/// status command can show recent migrations.
///
/// CAS on `modRevision` enforces Rule MIG-3 (one migration per instrument
/// in flight at a time): if another coordinator action raced and already
/// wrote a `SUBSCRIBE` record for the same instrument, the second
/// initiator's CAS fails and the migrator surfaces `MIGRATION_IN_FLIGHT`.
public final class EtcdMigrationStore implements MigrationStore {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdMigrationStore.class);

    private final Client client;
    private final String keyPrefix;
    private final ObjectMapper mapper;

    /// Creates a migration store persisting records under an etcd key prefix.
    ///
    /// @param clientArg the jetcd client
    /// @param keyPrefixArg the etcd key prefix for migration records (must end with `/`)
    public EtcdMigrationStore(final Client clientArg, final String keyPrefixArg) {
        if (!keyPrefixArg.endsWith("/")) {
            throw new IllegalArgumentException("keyPrefix must end with '/' — got " + keyPrefixArg);
        }
        this.client = clientArg;
        this.keyPrefix = keyPrefixArg;
        this.mapper = new ObjectMapper();
    }

    @Override
    public Optional<MigrationWithRevision> read(final int instrumentId) {
        try {
            GetResponse resp = client.getKVClient().get(keyFor(instrumentId))
                .get(5, TimeUnit.SECONDS);
            if (resp.getKvs().isEmpty()) {
                return Optional.empty();
            }
            KeyValue kv = resp.getKvs().get(0);
            MigrationRecord record = mapper.readValue(
                kv.getValue().getBytes(), MigrationRecord.class);
            return Optional.of(new MigrationWithRevision(record, kv.getModRevision()));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading migration", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading migration", e);
        }
    }

    @Override
    public List<MigrationRecord> readAll() {
        try {
            GetResponse resp = client.getKVClient().get(
                ByteSequence.from(keyPrefix, StandardCharsets.UTF_8),
                GetOption.builder().isPrefix(true).build())
                .get(5, TimeUnit.SECONDS);
            List<MigrationRecord> out = new ArrayList<>(resp.getKvs().size());
            for (final KeyValue kv : resp.getKvs()) {
                out.add(mapper.readValue(kv.getValue().getBytes(), MigrationRecord.class));
            }
            return out;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading migrations", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading migrations", e);
        }
    }

    @Override
    public Optional<Long> compareAndWrite(final MigrationRecord next, final long expectedModRevision) {
        ByteSequence key = keyFor(next.instrumentId());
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
            LOG.debug("Migration CAS write: instrument={} phase={} rev={}",
                next.instrumentId(), next.phase(), newRev);
            return Optional.of(newRev);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted writing migration", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed writing migration", e);
        }
    }

    @Override
    public void deleteForTest(final int instrumentId) {
        try {
            client.getKVClient().delete(keyFor(instrumentId)).get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("delete for test failed: {}", e.getMessage());
        }
    }

    private ByteSequence keyFor(final int instrumentId) {
        return ByteSequence.from(
            keyPrefix + Integer.toString(instrumentId),
            StandardCharsets.UTF_8);
    }

}
