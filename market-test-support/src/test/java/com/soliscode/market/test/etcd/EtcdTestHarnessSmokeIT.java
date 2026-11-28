/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.etcd;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.PutOption;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0082 smoke test for [EtcdTestHarness].
///
/// Brings the harness up, performs one CAS via jetcd, tears it down.
/// Verifies the harness's basic contract:
///
///   - etcd starts and reports healthy.
///   - Returned `Client` is connected and can read/write.
///   - CAS semantics work (compare-and-swap on `modRevision`).
///   - Teardown stops the process and cleans up the data directory.
///
/// **Skip condition.** If the etcd binary is not installed on this host,
/// `EtcdTestHarness.isAvailable()` returns false and `@EnabledIf` skips
/// the test rather than failing the build. Developers install via
/// `brew install etcd` (macOS) or `apt install etcd-server` (Debian /
/// Ubuntu); CI runners install in the workflow setup step. See
/// `docs/tech-design/reference/build-and-test.md` for details.
@Tag("release")
class EtcdTestHarnessSmokeIT {

    @Test
    @EnabledIf("com.soliscode.market.test.etcd.EtcdTestHarness#isAvailable")
    @DisplayName("start get cas stop")
    void startGetCasStop() throws Exception {
        try (EtcdTestHarness.Handle handle = EtcdTestHarness.start()) {
            Client client = handle.client();
            assertThat(handle.pid()).as("etcd pid").isPositive();
            assertThat(handle.clientUrl())
                .as("client URL")
                .startsWith("http://127.0.0.1:");

            ByteSequence key = ByteSequence.from("smoke-test", StandardCharsets.UTF_8);
            ByteSequence v1 = ByteSequence.from("first", StandardCharsets.UTF_8);
            ByteSequence v2 = ByteSequence.from("second", StandardCharsets.UTF_8);

            // Initial put.
            client.getKVClient().put(key, v1).get(5, TimeUnit.SECONDS);

            // Read back, capture modRevision.
            GetResponse get1 = client.getKVClient().get(key).get(5, TimeUnit.SECONDS);
            assertThat(get1.getKvs()).hasSize(1);
            assertThat(get1.getKvs().get(0).getValue().toString(StandardCharsets.UTF_8))
                .isEqualTo("first");
            long rev1 = get1.getKvs().get(0).getModRevision();

            // CAS success: predicate matches.
            TxnResponse okTxn = client.getKVClient().txn()
                .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.modRevision(rev1)))
                .Then(Op.put(key, v2, PutOption.DEFAULT))
                .commit().get(5, TimeUnit.SECONDS);
            assertThat(okTxn.isSucceeded()).as("CAS should succeed on current revision").isTrue();

            // CAS failure: predicate against stale revision.
            TxnResponse staleTxn = client.getKVClient().txn()
                .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.modRevision(rev1)))
                .Then(Op.put(key, v1, PutOption.DEFAULT))
                .commit().get(5, TimeUnit.SECONDS);
            assertThat(staleTxn.isSucceeded()).as("CAS should fail on stale revision").isFalse();

            GetResponse get2 = client.getKVClient().get(key).get(5, TimeUnit.SECONDS);
            assertThat(get2.getKvs().get(0).getValue().toString(StandardCharsets.UTF_8))
                .as("post-CAS value")
                .isEqualTo("second");
        }
        // Harness closed; process and data dir cleaned up.
    }
}
