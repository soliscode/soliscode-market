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

import com.soliscode.market.orchestrator.session.SessionBinding;
import com.soliscode.market.orchestrator.session.SessionBindingStore;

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

/// Production jetcd-backed implementation of [SessionBindingStore].
///
/// One key per region at
/// `<keyPrefix>/<region>/active-binding`. CAS-on-modRevision
/// matches the pattern used by every other orchestrator etcd store
/// (`EtcdHandoffStore`, `EtcdManifestStore`, etc.).
public final class EtcdSessionBindingStore implements SessionBindingStore {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdSessionBindingStore.class);

    private final Client client;
    private final String keyPrefix;
    private final ObjectMapper mapper;

    /// Creates a session-binding store persisting bindings under an etcd key prefix.
    ///
    /// @param clientArg the jetcd client
    /// @param keyPrefixArg the etcd key prefix for session bindings (must end with `/`)
    public EtcdSessionBindingStore(final Client clientArg, final String keyPrefixArg) {
        if (!keyPrefixArg.endsWith("/")) {
            throw new IllegalArgumentException("keyPrefix must end with '/' — got " + keyPrefixArg);
        }
        this.client = clientArg;
        this.keyPrefix = keyPrefixArg;
        this.mapper = new ObjectMapper();
    }

    @Override
    public Optional<BindingWithRevision> read(final String region, final int gateway) {
        try {
            GetResponse resp = client.getKVClient().get(keyFor(region, gateway))
                .get(5, TimeUnit.SECONDS);
            if (resp.getKvs().isEmpty()) {
                return Optional.empty();
            }
            KeyValue kv = resp.getKvs().get(0);
            SessionBinding b = mapper.readValue(kv.getValue().getBytes(), SessionBinding.class);
            return Optional.of(new BindingWithRevision(b, kv.getModRevision()));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted reading session binding", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed reading session binding", e);
        }
    }

    @Override
    public Optional<Long> compareAndWrite(final SessionBinding next, final long expectedModRevision,
            final int gateway) {
        ByteSequence key = keyFor(next.region(), gateway);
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
            LOG.info("Session binding written: region={} activeHost={} operator={} rev={}",
                next.region(), next.activeHostId(), next.boundByOperator(), newRev);
            return Optional.of(newRev);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EtcdStoreException("interrupted writing session binding", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new EtcdStoreException("failed writing session binding", e);
        }
    }

    @Override
    public void deleteForTest(final String region) {
        try {
            client.getKVClient().delete(keyFor(region, 1)).get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("delete for test failed: {}", e.getMessage());
        }
    }

    /// T-0522 (ADR 057, section 6): gateway 1's binding is the region's key from before several
    /// gateways, so that a takeover made before the upgrade still holds; gateway `g` of 2 or more has
    /// `<prefix><region>/gateway-<g>/active-binding`.
    private ByteSequence keyFor(final String region, final int gateway) {
        return ByteSequence.from(keyPrefix + region + (gateway <= 1 ? "" : "/gateway-" + gateway)
            + "/active-binding", StandardCharsets.UTF_8);
    }
}
