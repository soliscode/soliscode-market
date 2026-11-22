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

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.manifest.DeploymentManifest;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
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

/// Etcd-backed store for the venue's [DeploymentManifest].
///
/// Persists exactly one manifest at a well-known key (default
/// `/market/orchestrator/manifest`). Updates use CAS on `modRevision`
/// so two coordinators racing to apply different manifests cannot both
/// land — only the one whose CAS matches the current revision succeeds.
///
/// Mirrors the existing `EtcdHandoffStore` pattern from the T-0081 spike.
///
/// **Note:** validation is not the store's responsibility — callers must
/// invoke [com.soliscode.market.orchestrator.manifest.ManifestValidator]
/// before write to enforce ADR-027's per-topology rules.
public final class EtcdManifestStore {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdManifestStore.class);

    private final Client client;
    private final ByteSequence key;
    private final ObjectMapper mapper;

    /// Creates a manifest store backed by a single etcd key.
    ///
    /// @param clientArg the jetcd client
    /// @param keyPath the etcd key holding the deployment manifest
    public EtcdManifestStore(final Client clientArg, final String keyPath) {
        this.client = clientArg;
        this.key = ByteSequence.from(keyPath, StandardCharsets.UTF_8);
        this.mapper = new ObjectMapper();
    }

    /// Reads the current manifest + its `modRevision`. Returns empty when
    /// no manifest has been written yet (initial deploy state).
    ///
    /// @return the current manifest with its revision, or empty if none exists
    public Optional<ManifestWithRevision> read() {
        try {
            GetResponse resp = client.getKVClient().get(key).get(5, TimeUnit.SECONDS);
            if (resp.getKvs().isEmpty()) {
                return Optional.empty();
            }
            KeyValue kv = resp.getKvs().get(0);
            DeploymentManifest m = mapper.readValue(
                kv.getValue().getBytes(), DeploymentManifest.class);
            return Optional.of(new ManifestWithRevision(m, kv.getModRevision()));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading manifest", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading manifest", e);
        }
    }

    /// Writes a new manifest conditional on the current revision being
    /// `expectedModRevision`. Returns the new revision on success or
    /// empty if the CAS failed (caller re-reads + retries).
    ///
    /// Pass `expectedModRevision = 0` for the initial create.
    ///
    /// @param next the manifest to write
    /// @param expectedModRevision the expected current revision, or 0 to create
    /// @return the new revision on success, or empty if the CAS failed
    public Optional<Long> compareAndWrite(final DeploymentManifest next, final long expectedModRevision) {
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
            LOG.info("Manifest written: version={} topology={} region={} rev={}",
                next.version(), next.topology(), next.region(), newRev);
            return Optional.of(newRev);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted writing manifest", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed writing manifest", e);
        }
    }

    /// Test-only: removes the manifest entirely.
    public void deleteForTest() {
        try {
            client.getKVClient().delete(key).get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("delete for test failed: {}", e.getMessage());
        }
    }

    /// A manifest paired with the etcd `modRevision` it was read at.
    /// Callers pass `modRevision()` back into [#compareAndWrite] to
    /// perform an atomic update.
    ///
    /// @param manifest the deployment manifest that was read
    /// @param modRevision the etcd revision the manifest was read at
    public record ManifestWithRevision(DeploymentManifest manifest, long modRevision) {
        /// Unwraps an optional manifest-with-revision to a nullable reference.
        ///
        /// @param opt the optional to unwrap
        /// @return the contained value, or null if the optional is empty
        public static @Nullable ManifestWithRevision orNull(
                final Optional<ManifestWithRevision> opt) {
            return opt.orElse(null);
        }
    }
}
