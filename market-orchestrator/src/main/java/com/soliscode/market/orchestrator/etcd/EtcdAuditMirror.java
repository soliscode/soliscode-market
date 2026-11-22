/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.etcd;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.options.GetOption;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Cross-process-visible mirror of orchestrator audit records.
///
/// **This is not the source of truth.** Per Rule OBS-3, audit records
/// dual-write to (a) the matching command log via the `AUDIT_EVENT`
/// admin command type and (b) the orchestrator's local Chronicle Queue.
/// Both writes must succeed for the originating action to return OK.
///
/// This etcd mirror exists so standby coordinators, operator tooling,
/// and downstream observers can read recent records without scraping the
/// matching command log or the per-host CQ. Records are appended at
/// `/market/orchestrator/audit-mirror/<recordId>` and rotated by a
/// background sweep (kept ~24 h by default per F-036 design.md §2);
/// rotation is out of scope for this store — the sweep is a separate
/// scheduled task.
///
/// Etcd-mirror failures do not fail the originating action; they only
/// degrade cross-process visibility. Use the local CQ for guaranteed
/// durability.
public final class EtcdAuditMirror implements AuditMirror {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdAuditMirror.class);

    private final Client client;
    private final String keyPrefix;
    private final ObjectMapper mapper;

    /// Creates a mirror writing audit records under the given etcd key prefix.
    ///
    /// @param clientArg the jetcd client
    /// @param keyPrefixArg the etcd key prefix to mirror records under (must end with `/`)
    public EtcdAuditMirror(final Client clientArg, final String keyPrefixArg) {
        if (!keyPrefixArg.endsWith("/")) {
            throw new IllegalArgumentException("keyPrefix must end with '/' — got " + keyPrefixArg);
        }
        this.client = clientArg;
        this.keyPrefix = keyPrefixArg;
        this.mapper = new ObjectMapper();
    }

    /// Append an audit record. Last-write-wins per recordId is fine —
    /// recordIds are uuid-based so collisions are not expected.
    @Override
    public void append(final AuditRecord record) {
        try {
            byte[] body = mapper.writeValueAsBytes(record);
            client.getKVClient().put(
                ByteSequence.from(keyPrefix + record.recordId(), StandardCharsets.UTF_8),
                ByteSequence.from(body))
                .get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("interrupted appending audit mirror record {}", record.recordId());
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            // Mirror is best-effort — failure is logged, not propagated.
            LOG.warn("audit mirror append failed for record {}: {}",
                record.recordId(), e.getMessage());
        }
    }

    /// Read every audit record currently mirrored. Returns records in
    /// etcd's natural key order (lexicographic on recordId) — since
    /// recordIds start with `epochMillis-`, this is approximately
    /// chronological.
    @Override
    public List<AuditRecord> readAll() {
        try {
            GetResponse resp = client.getKVClient().get(
                ByteSequence.from(keyPrefix, StandardCharsets.UTF_8),
                GetOption.builder().isPrefix(true).build())
                .get(5, TimeUnit.SECONDS);
            List<AuditRecord> out = new ArrayList<>(resp.getKvs().size());
            for (final KeyValue kv : resp.getKvs()) {
                out.add(mapper.readValue(kv.getValue().getBytes(), AuditRecord.class));
            }
            return out;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading audit mirror", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading audit mirror", e);
        }
    }

    /// Test-only: deletes every mirrored audit record under the key prefix.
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
