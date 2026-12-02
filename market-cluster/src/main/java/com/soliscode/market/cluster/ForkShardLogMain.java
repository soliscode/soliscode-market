/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.security.SecureRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// T-0511 (ADR 054) — the operator's command line that forks a matching shard's log after the log
/// was restored from saved directories: it starts a new log incarnation, so that no output record,
/// `ExecID` or trade id of the lost end of the log is ever given again.
///
/// **The procedure:** stop every gateway and consumer of the shard, put the saved directories in
/// place on every member, start the members, run this, and only then start the gateways, with new
/// stores of their own. This must be the first client to send after the restore: the restore
/// boundary that it records is where the last entry that wrote output ended when it connected.
///
/// **What it does:** it connects (a proposal, whose answer gives the shard's incarnation and the
/// restore boundary), sends a fence, then the fork with a new random number and that boundary, and
/// asks for the incarnation again. It logs the new number before it sends the fork. A proposal that
/// changes nothing and a fence write no output, so the boundary does not move while it tries.
///
/// **Run again** after it was cut off, it is given the number that it logged: if the shard is
/// already in that incarnation it only reports it, and if not it sends the fork with the same
/// number. Without the number, a second run after a fork was applied forks again.
///
/// Arguments: the members' ingress endpoints (`0=host:port,1=host:port,...`), the egress channel
/// (`aeron:udp?endpoint=host:0`), this command line's producer id, and optionally the number of an
/// earlier run, in hexadecimal. The exit status is 0 if the shard is in the new incarnation.
///
/// Thread safety: one thread.
public final class ForkShardLogMain {

    private static final Logger LOG = LoggerFactory.getLogger(ForkShardLogMain.class);
    private static final long TIMEOUT_NANOS = 60_000_000_000L;
    private static final long EPOCH_ORIGIN_SECONDS = 1_767_225_600L; // 2026-01-01T00:00:00Z, as the venue's producers
    private static final int OUTBOX = 16;
    private static final long EPOCH_WAIT_NANOS = 10_000_000L;
    private static final int HEX = 16;
    private static final int MIN_ARGS = 3;

    private ForkShardLogMain() {
    }

    /// What the fork needs of a client of the shard: [ClusterCommandClient], or a test's stand-in.
    interface Shard {

        /// The shard's log incarnation, 0 until its answer has arrived.
        ///
        /// @return the incarnation
        long incarnation();

        /// The restore boundary that came with the incarnation.
        ///
        /// @return the log position
        long restoreBoundary();

        /// Asks the shard for its incarnation again.
        void askIncarnation();

        /// Sends a fence.
        void sendFence();

        /// Sends the fork.
        ///
        /// @param incarnation the new incarnation
        /// @param boundary the restore boundary
        /// @return the fork's request number
        long sendFork(long incarnation, long boundary);

        /// Sets what receives the outcomes.
        ///
        /// @param listener the listener
        void onAck(ClusterCommandClient.AckListener listener);

        /// Polls the shard's answers.
        ///
        /// @return the work done
        int poll();
    }

    /// Forks one shard's log.
    ///
    /// @param args the ingress endpoints, the egress channel, the producer id, and optionally the
    ///        number of an earlier run in hexadecimal
    public static void main(final String[] args) {
        Runtime.getRuntime().exit(run(args));
    }

    /// Runs the command line.
    ///
    /// @param args as [#main]'s
    /// @return the exit status: 0 forked, 1 not forked, 2 wrong arguments
    static int run(final String[] args) {
        if (args.length < MIN_ARGS) {
            LOG.error("Usage: <ingress endpoints> <egress channel> <producer id> [<incarnation of an earlier run, "
                    + "hexadecimal>]");
            return 2;
        }
        long earlier = args.length > MIN_ARGS ? Long.parseUnsignedLong(args[MIN_ARGS], HEX) : 0L;
        int epoch = nextEpoch();
        try (MediaDriver driver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
                ClusterCommandClient client = ClusterCommandClient.connect(driver.aeronDirectoryName(), args[0],
                        args[1], Integer.parseInt(args[2]), epoch, OUTBOX, 1_000_000_000L,
                        (request, outcome, command) -> { })) {
            return fork(client, earlier) != 0L ? 0 : 1;
        }
    }

    /// This run's producer epoch: the seconds since the epochs' origin, taken at the start of the next
    /// second. Two runs one after the other therefore never share an epoch, and the later one's is
    /// the higher: with the same epoch, the shard would take the second run's fork for a repeat of
    /// the first run's request.
    ///
    /// @return the epoch
    static int nextEpoch() {
        long second = RealTime.millis() / 1_000L;
        while (RealTime.millis() / 1_000L == second) {
            LockSupport.parkNanos(EPOCH_WAIT_NANOS);
        }
        return (int) (second + 1 - EPOCH_ORIGIN_SECONDS);
    }

    /// Forks the log of the shard a client is connected to.
    ///
    /// @param client a client that has sent nothing yet, as a producer of its own
    /// @param earlier the number that an earlier, cut-off run logged, or 0 for a first run
    /// @return the shard's new incarnation, or 0 if the fork failed
    static long fork(final ClusterCommandClient client, final long earlier) {
        return fork(new Shard() {
            @Override
            public long incarnation() {
                return client.incarnation();
            }

            @Override
            public long restoreBoundary() {
                return client.restoreBoundary();
            }

            @Override
            public void askIncarnation() {
                client.askIncarnation();
            }

            @Override
            public void sendFence() {
                client.sendFence();
            }

            @Override
            public long sendFork(final long incarnation, final long boundary) {
                return client.sendFork(incarnation, boundary);
            }

            @Override
            public void onAck(final ClusterCommandClient.AckListener listener) {
                client.onAck(listener);
            }

            @Override
            public int poll() {
                return client.poll();
            }
        }, earlier, TIMEOUT_NANOS);
    }

    /// Forks the log of a shard.
    ///
    /// @param client the shard, through a client that has sent nothing yet
    /// @param earlier the number that an earlier, cut-off run logged, or 0 for a first run
    /// @param timeoutNanos how long to wait for each answer
    /// @return the shard's new incarnation, or 0 if the fork failed
    static long fork(final Shard client, final long earlier, final long timeoutNanos) {
        if (!await(client, () -> client.incarnation() != 0L, timeoutNanos)) {
            LOG.error("The shard did not answer with its log incarnation; nothing was sent");
            return 0L;
        }
        long parent = client.incarnation();
        long boundary = client.restoreBoundary();
        if (earlier != 0L && parent == earlier) {
            LOG.info("The shard is already in incarnation {}: the earlier run's fork was applied. Nothing sent.",
                    Long.toHexString(earlier));
            return earlier;
        }
        long incarnation = earlier != 0L ? earlier : newIncarnation();
        LOG.info("Forking the shard's log: incarnation {} -> {}, restore boundary {}. If this run is cut off, run "
                + "it again with {} as its last argument.", Long.toHexString(parent), Long.toHexString(incarnation),
                boundary, Long.toHexString(incarnation));
        int outcome = sendFork(client, incarnation, boundary, timeoutNanos);
        if (outcome == ClusterProtocol.STALE_EPOCH) {
            LOG.error("The fork was not applied: another run of this producer has a later epoch (this host's "
                    + "clock is behind that run's). Nothing changed. Run this on a host whose clock is right, or "
                    + "when the clocks agree, with {}.", Long.toHexString(incarnation));
            return 0L;
        }
        if (outcome != ClusterProtocol.APPLIED && outcome != ClusterProtocol.DUPLICATE) {
            LOG.error("The fork was not applied (outcome {}; -1 is no answer in the time allowed). If it was "
                    + "refused, nothing changed: run this again for another number. If it was not answered, run "
                    + "this again with {}.", outcome, Long.toHexString(incarnation));
            return 0L;
        }
        client.askIncarnation();
        await(client, () -> client.incarnation() != 0L, timeoutNanos);
        if (client.incarnation() != incarnation) {
            LOG.error("After the fork the shard reports incarnation {}, not {}", Long.toHexString(
                    client.incarnation()), Long.toHexString(incarnation));
            return 0L;
        }
        LOG.info("The shard's log is forked: incarnation {}, restore boundary {}", Long.toHexString(incarnation),
                boundary);
        return incarnation;
    }

    /// Sends the fence and the fork, and waits for the fork's outcome.
    ///
    /// @return the outcome, or -1 if none came in the time allowed
    private static int sendFork(final Shard client, final long incarnation, final long boundary,
            final long timeoutNanos) {
        int[] outcome = {-1};
        long[] forkRequest = {0L};
        client.onAck((request, result, command) -> {
            if (request == forkRequest[0]) {
                outcome[0] = result;
            }
        });
        client.sendFence();
        forkRequest[0] = client.sendFork(incarnation, boundary);
        await(client, () -> outcome[0] >= 0, timeoutNanos);
        return outcome[0];
    }

    private static long newIncarnation() {
        SecureRandom random = new SecureRandom();
        long incarnation = random.nextLong();
        while (!LogIncarnations.isValid(incarnation)) {
            incarnation = random.nextLong();
        }
        return incarnation;
    }

    private static boolean await(final Shard client, final BooleanSupplier done, final long timeoutNanos) {
        long deadline = System.nanoTime() + timeoutNanos;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) {
                return false;
            }
            if (client.poll() == 0) {
                Thread.onSpinWait();
            }
        }
        return true;
    }
}
