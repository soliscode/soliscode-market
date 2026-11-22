/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.marketdata;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

/// T-0266: [MarketDataSlotStore] in etcd: `<keyPrefix><region>/slots/<slot>`, JSON, written with
/// compare-and-set on the key's modification revision, as the orchestrator's other stores are.
public final class EtcdMarketDataSlotStore implements MarketDataSlotStore {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdMarketDataSlotStore.class);

    private final Client client;
    private final String keyPrefix;
    private final ObjectMapper mapper = new ObjectMapper();

    /// Creates the store.
    ///
    /// @param clientArg the jetcd client
    /// @param keyPrefixArg the layer's prefix (ending with `/`), e.g. `/market/orchestrator/market-data/`
    public EtcdMarketDataSlotStore(final Client clientArg, final String keyPrefixArg) {
        if (!keyPrefixArg.endsWith("/")) {
            throw new IllegalArgumentException("keyPrefix must end with '/' — got " + keyPrefixArg);
        }
        this.client = clientArg;
        this.keyPrefix = keyPrefixArg;
    }

    @Override
    public Map<Integer, BindingWithRevision> readAll(final String region) {
        ByteSequence prefix = ByteSequence.from(slotsPrefix(region), StandardCharsets.UTF_8);
        try {
            GetResponse resp = client.getKVClient().get(prefix, GetOption.builder().isPrefix(true).build())
                .get(5, TimeUnit.SECONDS);
            Map<Integer, BindingWithRevision> bindings = new HashMap<>();
            for (final KeyValue kv : resp.getKvs()) {
                MarketDataSlotBinding binding = mapper.readValue(kv.getValue().getBytes(), MarketDataSlotBinding.class);
                bindings.put(binding.slot(), new BindingWithRevision(binding, kv.getModRevision()));
            }
            return bindings;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted reading the market-data slots", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new IllegalStateException("failed reading the market-data slots", e);
        }
    }

    @Override
    public Optional<Long> compareAndWrite(final String region, final MarketDataSlotBinding next,
            final long expectedModRevision) {
        ByteSequence key = key(region, next.slot());
        try {
            ByteSequence value = ByteSequence.from(mapper.writeValueAsBytes(next));
            Txn txn = client.getKVClient().txn()
                .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.modRevision(expectedModRevision)))
                .Then(Op.put(key, value, PutOption.DEFAULT));
            TxnResponse resp = txn.commit().get(5, TimeUnit.SECONDS);
            if (!resp.isSucceeded()) {
                return Optional.empty();
            }
            LOG.info("Market-data slot {} of region {} bound to process {} by {}", next.slot(), region,
                next.process(), next.boundBy());
            return Optional.of(resp.getHeader().getRevision());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted writing a market-data slot", e);
        } catch (final ExecutionException | TimeoutException | JacksonException e) {
            throw new IllegalStateException("failed writing a market-data slot", e);
        }
    }

    @Override
    public void delete(final String region, final int slot) {
        try {
            client.getKVClient().delete(key(region, slot)).get(5, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (final ExecutionException | TimeoutException e) {
            LOG.warn("Market-data slot {} of region {} not deleted: {}", slot, region, e.getMessage());
        }
    }

    private String slotsPrefix(final String region) {
        return keyPrefix + region + "/slots/";
    }

    private ByteSequence key(final String region, final int slot) {
        return ByteSequence.from(slotsPrefix(region) + slot, StandardCharsets.UTF_8);
    }
}
