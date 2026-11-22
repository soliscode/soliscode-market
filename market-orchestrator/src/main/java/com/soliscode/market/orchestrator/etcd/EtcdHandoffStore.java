/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.etcd;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.handoff.HandoffRecord;
import com.soliscode.market.orchestrator.handoff.HandoffStore;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Txn;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.PutOption;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Thin etcd-backed store for the coordinator's [HandoffRecord].
///
/// Persists exactly one record at a well-known key. Updates use etcd's
/// compare-and-swap on the record's modRevision so two coordinators racing
/// the protocol cannot both advance state — only the one whose CAS lands
/// against the current revision succeeds.
///
/// The serialization format is JSON via Jackson — chosen for spike
/// debuggability (you can `etcdctl get` the key and read the state); a
/// production implementation would likely use SBE or a more compact wire.
public final class EtcdHandoffStore implements HandoffStore {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdHandoffStore.class);

    private final Client client;
    private final ByteSequence key;
    private final ObjectMapper mapper;

    /// Creates a handoff store backed by a single etcd key.
    ///
    /// @param clientArg the jetcd client
    /// @param keyPath the etcd key holding the handoff record
    public EtcdHandoffStore(final Client clientArg, final String keyPath) {
        this.client = clientArg;
        this.key = ByteSequence.from(keyPath, StandardCharsets.UTF_8);
        this.mapper = new ObjectMapper();
    }

    /// Reads the current handoff record + its modRevision. Returns empty
    /// when no record exists (initial state — coordinator must create one).
    @Override
    public Optional<RecordWithRevision> read() {
        try {
            GetResponse resp = client.getKVClient().get(key)
                .get(5, TimeUnit.SECONDS);
            if (resp.getKvs().isEmpty()) {
                return Optional.empty();
            }
            KeyValue kv = resp.getKvs().get(0);
            HandoffRecord record = mapper.readValue(
                kv.getValue().getBytes(), HandoffRecord.class);
            return Optional.of(new RecordWithRevision(record, kv.getModRevision()));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading handoff record", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading handoff record", e);
        }
    }

    /// Writes a new handoff record, conditional on the current record's
    /// modRevision being `expectedModRevision`. Returns the new revision on
    /// success, or empty if the CAS failed (caller must re-read and retry).
    /// Pass `expectedModRevision = 0` for the initial create.
    @Override
    public Optional<Long> compareAndWrite(final HandoffRecord next,
                                            final long expectedModRevision) {
        try {
            byte[] body = mapper.writeValueAsBytes(next);
            ByteSequence value = ByteSequence.from(body);
            KV kv = client.getKVClient();
            Txn txn = kv.txn()
                .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.modRevision(expectedModRevision)))
                .Then(Op.put(key, value, PutOption.DEFAULT));
            TxnResponse resp = txn.commit().get(5, TimeUnit.SECONDS);
            if (!resp.isSucceeded()) {
                return Optional.empty();
            }
            long newRev = resp.getHeader().getRevision();
            LOG.debug("handoff record CAS succeeded — epoch={} state={} rev={}",
                next.epoch(), next.state(), newRev);
            return Optional.of(newRev);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted writing handoff record", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed writing handoff record", e);
        }
    }

    /// Deletes the handoff record entirely. For test cleanup only.
    @Override
    public void deleteForTest() {
        try {
            client.getKVClient().delete(key).get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted deleting handoff record", e);
        } catch (final ExecutionException | TimeoutException e) {
            throw new EtcdStoreException("failed deleting handoff record", e);
        }
    }

}
