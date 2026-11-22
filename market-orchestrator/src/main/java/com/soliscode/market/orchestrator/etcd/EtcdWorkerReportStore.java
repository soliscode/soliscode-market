/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.etcd;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.soliscode.market.orchestrator.handoff.WorkerReport;
import com.soliscode.market.orchestrator.handoff.WorkerReportStore;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.kv.GetResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/// Per-worker report store. Each worker publishes a [WorkerReport] under
/// `/market/orchestrator/workers/<workerId>`; the coordinator reads them
/// to drive the handoff state machine via
/// {@code SeqNumFencedHandoff.WorkerReportPoller}.
public final class EtcdWorkerReportStore implements WorkerReportStore {

    /// etcd key prefix under which per-worker reports are published.
    public static final String WORKERS_KEY_PREFIX = "/market/orchestrator/workers/";

    private final Client client;
    private final ObjectMapper mapper = new ObjectMapper();

    /// Creates a worker-report store backed by etcd.
    ///
    /// @param clientArg the jetcd client
    public EtcdWorkerReportStore(final Client clientArg) {
        this.client = clientArg;
    }

    /// Publishes a worker's current report. Called by the worker process.
    @Override
    public void publish(final String workerId, final WorkerReport report) {
        try {
            byte[] body = mapper.writeValueAsBytes(report);
            client.getKVClient().put(
                ByteSequence.from(WORKERS_KEY_PREFIX + workerId, StandardCharsets.UTF_8),
                ByteSequence.from(body)).get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted publishing worker report", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed publishing worker report", e);
        }
    }

    @Override
    public WorkerReport read(final String workerId) {
        try {
            GetResponse resp = client.getKVClient().get(
                ByteSequence.from(WORKERS_KEY_PREFIX + workerId,
                    StandardCharsets.UTF_8))
                .get(5, TimeUnit.SECONDS);
            if (resp.getKvs().isEmpty()) {
                return WorkerReport.empty(workerId);
            }
            return mapper.readValue(
                resp.getKvs().get(0).getValue().getBytes(),
                WorkerReport.class);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading worker report", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading worker report", e);
        }
    }

    @Override public long lastAcceptedSeqNum(final String workerId) {
        return read(workerId).lastAcceptedSeqNum();
    }

    @Override public boolean isStopped(final String workerId) {
        return read(workerId).stopped();
    }

    @Override public long replayedSeqNum(final String workerId) {
        return read(workerId).replayedSeqNum();
    }

    @Override public long firstAcceptedAfterPromotion(final String workerId) {
        return read(workerId).firstAcceptedAfterPromotion();
    }
}
