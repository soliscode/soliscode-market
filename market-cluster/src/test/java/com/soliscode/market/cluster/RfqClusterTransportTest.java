/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;


import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0614 (ADR 066, section 5): a gateway's producer of RFQ's cluster, on a one-member cluster: it connects and is
/// given its epoch, its commands are applied, it sends nothing once closed (a second close changes nothing), and its
/// own thread keeps an idle producer's session alive.
@Tag("cluster-spike")
class RfqClusterTransportTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final int PRODUCER = 1;

    @Test
    @DisplayName("a gateway's transport is given its epoch, its commands are applied, and a closed one sends nothing")
    void aGatewaysTransportSendsUntilClosed() {
        Path dir = SpikeCluster.workDir("rfq-transport");
        int basePort = SpikeCluster.freePortBlock(10);
        ShardMember.Spec spec = new ShardMember.Spec(0, List.of(SpikeCluster.host()), basePort,
                dir.resolve("member-0").toFile(), true, "backoff", 2_000L);
        RfqClusteredService service = new RfqClusteredService(RfqClusterFixtures.engineFactory(timers -> { }),
                    "aeron:udp?control-mode=manual", List.of(), ClusterProtocol.OUTPUT_STREAM_ID,
                1 << 10);
        try (RfqClusterMember member = RfqClusterMember.launch(spec, service);
             MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                     .aeronDirectoryName(new File(dir.toFile(), "client-driver").getAbsolutePath())
                     .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true))) {
            RfqClusterTransport transport = RfqClusterTransport.connect(driver.aeronDirectoryName(),
                    spec.ingressEndpoints(), "aeron:udp?endpoint=" + SpikeCluster.host() + ":0", 4291, PRODUCER);
            try {
                assertThat(transport.awaitEpoch(TIMEOUT.toNanos())).as("the epoch is given").isTrue();
                assertThat(transport.epoch()).isPositive();
                assertThat(transport.poll()).as("events come from the recording").isNull();
                assertThat(transport.drain(e -> { }, 10)).isZero();

                long before = member.service().commandNumber();
                assertThat(transport.send(RfqClusterFixtures.logon(RfqClusterFixtures.session(PRODUCER, 1), "REQ1",
                        false, 1))).as("taken").isTrue();
                await(() -> member.service().commandNumber() > before && transport.unacknowledged() == 0,
                        "the logon applied and acknowledged");

                // Idle: the transport's thread sends its alive entries, each acknowledged.
                long applied = member.service().commandNumber();
                LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(3));
                assertThat(transport.unacknowledged()).isZero();
                assertThat(member.service().commandNumber()).as("alive entries").isGreaterThan(applied);
            } finally {
                transport.close();
                transport.close();
            }
            assertThat(transport.send(RfqClusterFixtures.logon(RfqClusterFixtures.session(PRODUCER, 2), "REQ2",
                    false, 1))).as("closed: not sent").isFalse();
        }
    }

    private static void await(final BooleanSupplier condition, final String what) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() - deadline).as(what).isNegative();
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }
}
