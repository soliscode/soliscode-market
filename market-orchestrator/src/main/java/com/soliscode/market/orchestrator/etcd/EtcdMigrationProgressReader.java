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

import com.soliscode.market.orchestrator.migration.MigrationProgress;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.kv.GetResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/// ADR 041 (T-0092) — reads the venue's progress on an instrument's move between shards
/// ([MigrationProgress]), which the session process's migration agent writes.
public final class EtcdMigrationProgressReader {

    private final Client client;
    private final String keyPrefix;
    private final ObjectMapper mapper = JsonMapper.builder()
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    /// Creates a reader.
    ///
    /// @param clientArg the jetcd client
    /// @param migrationsKeyPrefix the migration records' prefix; the progress records are beside it
    public EtcdMigrationProgressReader(final Client clientArg, final String migrationsKeyPrefix) {
        this.client = clientArg;
        this.keyPrefix = MigrationProgress.prefixFor(migrationsKeyPrefix);
    }

    /// The venue's progress on moving an instrument.
    ///
    /// @param instrumentId the instrument
    /// @return its progress, if the agent has written any
    public Optional<MigrationProgress> read(final int instrumentId) {
        try {
            GetResponse resp = client.getKVClient()
                .get(ByteSequence.from(keyPrefix + instrumentId, StandardCharsets.UTF_8))
                .get(5, TimeUnit.SECONDS);
            if (resp.getKvs().isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(mapper.readValue(resp.getKvs().get(0).getValue().getBytes(), MigrationProgress.class));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted reading migration progress", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new IllegalStateException("failed reading migration progress of instrument " + instrumentId, e);
        }
    }
}
