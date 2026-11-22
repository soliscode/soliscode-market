/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;
import com.soliscode.market.cluster.ShardMigrationAgent;
import com.soliscode.market.cluster.ShardedClusterTransport;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.options.GetOption;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/// ADR 041 (T-0092) — the session process's link between the coordinator's instrument migrations
/// and its [ShardMigrationAgent]: it reads the coordinator's migration records in etcd
/// (`<prefix><instrumentId>`, written by `InstrumentMigrator`) and writes the agent's progress
/// beside them (`<prefix without its slash>-progress/<instrumentId>`, read by `VenueMigration`).
///
/// | Record phase | The agent |
/// |--------------|-----------|
/// | `SUBSCRIBE` (and the phases up to `SYNC`) | starts the move: asks the source shard for a copy |
/// | `CUT_OVER` | holds the instrument's commands and fences the source |
/// | `ABORTED` | abandons the move, if it is not past its fence |
///
/// Only the instrument, its shards, the phase and its start time are read, so the venue does not
/// depend on the orchestrator's types. A record is followed once per start time: a finished move is
/// not started again by a later read of its record.
///
/// Thread safety: one thread of its own, started by [#start].
public final class MigrationFollower implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MigrationFollower.class);
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    private final Client client;
    private final String recordsPrefix;
    private final String progressPrefix;
    private final ShardMigrationAgent agent;
    private final ShardedClusterTransport venue;
    private final ObjectMapper mapper = new ObjectMapper();
    /// The start time of the move followed for each instrument.
    private final Map<Integer, Long> followed = new HashMap<>();
    /// The last progress written for each instrument.
    private final Map<Integer, String> written = new HashMap<>();
    private final Thread thread;
    private volatile boolean running = true;

    /// Connects to etcd.
    ///
    /// @param endpoints etcd endpoints, comma-separated
    /// @param keyPrefix the migration records' prefix, e.g. `/market/orchestrator/migrations/`
    /// @param venueArg the session's transport to the shards
    public MigrationFollower(final String endpoints, final String keyPrefix, final ShardedClusterTransport venueArg) {
        this(Client.builder().endpoints(endpoints.split(",")).build(), keyPrefix, venueArg,
                new ShardMigrationAgent(venueArg));
    }

    /// Follows through a given etcd client and agent.
    ///
    /// @param clientArg the etcd client
    /// @param keyPrefix the migration records' prefix
    /// @param venueArg the session's transport to the shards
    /// @param agentArg the agent that moves the instruments
    MigrationFollower(final Client clientArg, final String keyPrefix, final ShardedClusterTransport venueArg,
            final ShardMigrationAgent agentArg) {
        this.client = clientArg;
        this.recordsPrefix = keyPrefix.endsWith("/") ? keyPrefix : keyPrefix + "/";
        this.progressPrefix = recordsPrefix.substring(0, recordsPrefix.length() - 1) + "-progress/";
        this.venue = venueArg;
        this.agent = agentArg;
        this.thread = new Thread(this::run, "migration-follower");
        this.thread.setDaemon(true);
    }

    /// Starts following.
    public void start() {
        LOG.info("Migration follower: records under {}, progress under {}", recordsPrefix, progressPrefix);
        thread.start();
    }

    /// The agent the follower drives.
    ///
    /// @return the agent
    public ShardMigrationAgent agent() {
        return agent;
    }

    private void run() {
        while (running) {
            try {
                followRecords();
                writeProgress();
            } catch (final RuntimeException e) {
                LOG.warn("Migration follower: {}", e.toString());
            }
            LockSupport.parkNanos(POLL_NANOS);
        }
    }

    private void followRecords() {
        for (final KeyValue kv : read(recordsPrefix)) {
            JsonNode record;
            try {
                record = mapper.readTree(kv.getValue().getBytes());
            } catch (final JacksonException e) {
                LOG.warn("Migration follower: unreadable record {}: {}", kv.getKey(), e.getMessage());
                continue;
            }
            follow(record.path("instrumentId").asInt(), record.path("sourceShardId").asInt(),
                    record.path("targetShardId").asInt(), record.path("phase").asText(""),
                    record.path("startedAtEpochMillis").asLong());
        }
    }

    /// Acts on one migration record.
    ///
    /// @param instrumentId the instrument moved
    /// @param source the shard it moves from
    /// @param target the shard it moves to
    /// @param phase the coordinator's phase of the move
    /// @param startedAt when the move started: a record is followed once per start time
    void follow(final int instrumentId, final int source, final int target, final String phase,
            final long startedAt) {
        Long current = followed.get(instrumentId);
        boolean thisMove = current != null && current == startedAt;
        switch (phase) {
            case "SUBSCRIBE", "INITIAL_SNAPSHOT", "CATCH_UP", "SYNC" -> {
                if (!thisMove) {
                    followed.put(instrumentId, startedAt);
                    begin(instrumentId, source, target);
                }
            }
            case "CUT_OVER" -> {
                Optional<ShardMigrationAgent.Progress> progress = agent.progress(instrumentId);
                if (thisMove && progress.isPresent()
                        && progress.get().state() == ShardMigrationAgent.State.CATCHING_UP) {
                    agent.cutOver(instrumentId);
                }
            }
            case "ABORTED" -> {
                if (thisMove) {
                    agent.cancel(instrumentId);
                }
            }
            default -> {
                // DONE, or a phase this venue does not act on.
            }
        }
    }

    private void begin(final int instrumentId, final int source, final int target) {
        if (venue.shardOf(instrumentId) != source) {
            fail(instrumentId, "instrument " + instrumentId + " is on shard " + venue.shardOf(instrumentId)
                    + ", not on shard " + source);
            return;
        }
        try {
            agent.begin(instrumentId, target);
        } catch (final IllegalArgumentException | IllegalStateException e) {
            fail(instrumentId, e.getMessage());
        }
    }

    /// Writes each followed move's progress, where it changed.
    void writeProgress() {
        for (final Integer instrumentId : followed.keySet()) {
            agent.progress(instrumentId).ifPresent(p -> put(instrumentId, json(p.instrumentId(), p.state().name(),
                    p.copiedAt(), p.head(), p.applied(), p.fencedAt(), p.error())));
        }
    }

    private void fail(final int instrumentId, final @Nullable String why) {
        LOG.error("Migration follower: instrument {} not moved: {}", instrumentId, why);
        put(instrumentId, json(instrumentId, ShardMigrationAgent.State.FAILED.name(), -1, -1, -1, -1, why));
    }

    private String json(final int instrumentId, final String state, final long copiedAt, final long head,
            final long applied, final long fencedAt, final @Nullable String error) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("instrumentId", instrumentId);
        fields.put("state", state);
        fields.put("copiedAt", copiedAt);
        fields.put("head", head);
        fields.put("applied", applied);
        fields.put("fencedAt", fencedAt);
        fields.put("error", error);
        return mapper.writeValueAsString(fields);
    }

    /// Writes a progress record if it changed (its write time is left out of the comparison).
    private void put(final int instrumentId, final String body) {
        if (body.equals(written.get(instrumentId))) {
            return;
        }
        written.put(instrumentId, body);
        String stamped = body.substring(0, body.length() - 1) + ",\"updatedAtEpochMillis\":" + RealTime.millis()
                + "}";
        try {
            client.getKVClient().put(key(progressPrefix + instrumentId), ByteSequence.from(stamped,
                    StandardCharsets.UTF_8)).get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            written.remove(instrumentId); // written again at the next poll
            LOG.warn("Migration follower: could not write the progress of instrument {}: {}", instrumentId,
                    e.toString());
        }
    }

    private List<KeyValue> read(final String prefix) {
        try {
            GetResponse response = client.getKVClient().get(key(prefix), GetOption.builder().isPrefix(true).build())
                    .get(5, TimeUnit.SECONDS);
            return response.getKvs();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (final ExecutionException | TimeoutException e) {
            throw new IllegalStateException("could not read " + prefix, e);
        }
    }

    private static ByteSequence key(final String key) {
        return ByteSequence.from(key, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        running = false;
        thread.interrupt();
        client.close();
    }
}
