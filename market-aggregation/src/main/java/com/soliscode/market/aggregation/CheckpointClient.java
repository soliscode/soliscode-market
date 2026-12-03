/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntUnaryOperator;

import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.cluster.ClientBlockException;
import com.soliscode.market.cluster.OutputRecordingException;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;

/// T-0539 (ADR 055, section 8) — copies a peer's newest checkpoint into a replica that has none.
///
/// It asks every peer for its newest checkpoint's heading, takes one that is not incomplete before
/// one that is and then the one that is furthest on, copies it, checks it as at start-up, and
/// **tries it before it is kept**: readers that apply nothing are opened at its places, and the
/// copy is kept only if each has read, without an error, to the end of its recording as it was. A
/// checkpoint from the lost end of a restored log, or one whose place no follower holds, is thrown
/// away, and the next candidate is tried.
///
/// Thread safety: none; the replica's applying thread, before it reads.
final class CheckpointClient {

    private static final Logger LOG = LoggerFactory.getLogger(CheckpointClient.class);
    private static final long ANSWER_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long CHUNK_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final int ANSWER_STREAM = 4211;

    private final Aeron aeron;
    private final ReplicaSettings settings;
    private final CheckpointStore store;
    private final IntUnaryOperator leader;
    private final Consumer<String> waitingFor;
    private final BooleanSupplier stopping;
    private final UnsafeBuffer request = new UnsafeBuffer(new byte[512]);
    private long correlation;
    /// Whether the last copy did not arrive whole (and was not a checkpoint that was refused).
    private boolean lastCopyFailed;

    /// One peer's newest checkpoint.
    record Offer(String peer, long count, long length, CheckpointFile.Heading heading) {
    }

    /// Creates the client.
    ///
    /// @param aeronArg the replica's Aeron client
    /// @param settingsArg the replica's settings
    /// @param storeArg the replica's checkpoints
    /// @param leaderArg each shard's leader, or [LeaderWatch#UNKNOWN]
    /// @param waitingForArg told what the client waits for
    /// @param stoppingArg whether the replica is stopping
    CheckpointClient(final Aeron aeronArg, final ReplicaSettings settingsArg, final CheckpointStore storeArg,
            final IntUnaryOperator leaderArg, final Consumer<String> waitingForArg,
            final BooleanSupplier stoppingArg) {
        this.aeron = aeronArg;
        this.settings = settingsArg;
        this.store = storeArg;
        this.leader = leaderArg;
        this.waitingFor = waitingForArg;
        this.stopping = stoppingArg;
    }

    /// Puts the peers' checkpoints in the order in which they are tried: one that is not incomplete
    /// before one that is, then the one that is furthest on.
    static void rank(final List<Offer> offers) {
        offers.sort(Comparator.comparing((Offer offer) -> !offer.heading().incompleteFrom().isEmpty())
                .thenComparing(offer -> -offer.heading().progress()));
    }

    /// Copies, tries and installs a peer's checkpoint.
    ///
    /// @return the state of the installed checkpoint; or `null` if every peer has answered and none
    ///         has a checkpoint that can be used (the replica then starts at the recordings' first
    ///         records), or if the replica is stopping
    @Nullable OrderRecords copyNewest() {
        String host = ReplicaSettings.hostOf(settings.replayEndpoint());
        try (Subscription answers = aeron.addSubscription(CheckpointCopy.channel(host + ":0"), ANSWER_STREAM)) {
            String answerChannel = null;
            while (answerChannel == null && !stopping.getAsBoolean()) {
                answerChannel = answers.tryResolveChannelEndpointPort();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            while (!stopping.getAsBoolean() && answerChannel != null) {
                Round round = round(answers, answerChannel);
                if (round.installed != null || round.waitsFor == null) {
                    return round.installed; // installed, or every peer answered and none can be used
                }
                // A peer that does not answer, or whose copy did not arrive whole, is asked again:
                // starting without its checkpoint could leave orders without a record.
                waitingFor.accept(round.waitsFor);
                LOG.warn("The replica has no checkpoint, and waits: {}", round.waitsFor);
                LockSupport.parkNanos(RETRY_NANOS);
            }
        }
        return null;
    }

    /// What asking every peer once gave: an installed checkpoint, or what to wait for, or neither.
    private record Round(@Nullable OrderRecords installed, @Nullable String waitsFor) {
    }

    /// Asks every peer once, and copies and tries their checkpoints in order.
    private Round round(final Subscription answers, final String answerChannel) {
        List<Offer> offers = new ArrayList<>();
        String waitsFor = null;
        for (final String peer : settings.peers()) {
            Object answer = askHeading(peer, answers, answerChannel);
            if (answer instanceof Offer offer) {
                offers.add(offer);
            } else if (answer == null) {
                waitsFor = "the peer " + peer + " does not answer; an operator who knows that it is gone for "
                        + "good takes it out of the peers";
            }
        }
        rank(offers);
        for (final Offer offer : offers) {
            OrderRecords installed = copyAndTry(offer, answers, answerChannel);
            if (installed != null || stopping.getAsBoolean()) {
                return new Round(installed, null);
            }
            if (lastCopyFailed) {
                // The round ends here: a lower-ranked peer's checkpoint (an incomplete one, or one
                // less far on) is not taken because a better one's copy failed once.
                return new Round(null, "the copy of the peer " + offer.peer() + "'s checkpoint did not arrive "
                        + "whole; it is asked for again");
            }
        }
        return new Round(null, waitsFor);
    }

    /// Asks a peer for its newest checkpoint's heading.
    ///
    /// @return the offer; `Boolean.FALSE` if the peer has none that this release reads; `null` if it
    ///         did not answer
    private @Nullable Object askHeading(final String peer, final Subscription answers, final String answerChannel) {
        Object[] answer = new Object[1];
        long id = ask(peer, CheckpointCopy.ASK_HEADING, 0L, answerChannel);
        if (id < 0) {
            return null;
        }
        FragmentAssembler assembler = new FragmentAssembler((buffer, offset, length, header) -> {
            if (buffer.getLong(offset + CheckpointCopy.CORRELATION_OFFSET) != id) {
                return;
            }
            int type = buffer.getInt(offset + CheckpointCopy.TYPE_OFFSET);
            if (type == CheckpointCopy.HEADING) {
                byte[] bytes = new byte[buffer.getInt(offset + CheckpointCopy.HEADING_BYTES_OFFSET)];
                buffer.getBytes(offset + CheckpointCopy.HEADING_BYTES_OFFSET + Integer.BYTES, bytes);
                CheckpointFile.Heading heading = CheckpointFile.parseHeading(bytes);
                answer[0] = heading == null || heading.places().size() > settings.shards().size() ? Boolean.FALSE
                        : new Offer(peer, buffer.getLong(offset + CheckpointCopy.COUNT_OFFSET),
                                buffer.getLong(offset + CheckpointCopy.LENGTH_OFFSET), heading);
            } else {
                if (type == CheckpointCopy.OTHER_VERSION) {
                    LOG.warn("The peer {} writes checkpoints of format version {}, and this release reads {}: it "
                            + "is passed by", peer, buffer.getInt(offset + CheckpointCopy.ANSWER_BODY_OFFSET),
                            CheckpointFile.FORMAT_VERSION);
                }
                answer[0] = Boolean.FALSE;
            }
        });
        long deadline = System.nanoTime() + ANSWER_NANOS;
        while (answer[0] == null && System.nanoTime() - deadline < 0 && !stopping.getAsBoolean()) {
            if (answers.poll(assembler, 4) == 0) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
        }
        return answer[0];
    }

    /// Sends a request.
    ///
    /// @return its correlation id, or -1 if the peer cannot be reached
    private long ask(final String peer, final int what, final long wanted, final String answerChannel) {
        long id = ++correlation;
        request.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.REQUEST);
        request.putInt(CheckpointCopy.VERSION_OFFSET, CheckpointFile.FORMAT_VERSION);
        request.putLong(CheckpointCopy.CORRELATION_OFFSET, id);
        request.putInt(CheckpointCopy.ASK_OFFSET, what);
        request.putLong(CheckpointCopy.WANTED_OFFSET, wanted);
        request.putInt(CheckpointCopy.ANSWER_STREAM_OFFSET, ANSWER_STREAM);
        int length = CheckpointCopy.ANSWER_CHANNEL_OFFSET
                + request.putStringAscii(CheckpointCopy.ANSWER_CHANNEL_OFFSET, answerChannel);
        try (ExclusivePublication to = aeron.addExclusivePublication(CheckpointCopy.channel(peer),
                CheckpointCopy.STREAM_ID)) {
            long deadline = System.nanoTime() + ANSWER_NANOS;
            while (to.offer(request, 0, length) < 0) {
                if (System.nanoTime() - deadline > 0 || stopping.getAsBoolean()) {
                    return -1L;
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
        }
        return id;
    }

    /// Copies a peer's checkpoint, checks it, tries it, and installs it.
    ///
    /// @return the installed state, or `null` if the copy failed or the trial refused it
    private @Nullable OrderRecords copyAndTry(final Offer offer, final Subscription answers,
            final String answerChannel) {
        Path target = store.copyTarget();
        lastCopyFailed = false;
        try {
            if (!copy(offer, answers, answerChannel, target)) {
                lastCopyFailed = true;
                LOG.warn("The copy of checkpoint {} of the peer {} did not arrive whole: it is thrown away",
                        offer.count(), offer.peer());
                return null;
            }
            CheckpointFile.Heading heading = CheckpointFile.heading(target); // checks the whole file
            if (!trial(heading, offer)) {
                return null;
            }
            Path installed = store.install(target);
            LOG.info("Copied checkpoint {} of the peer {} as {}", offer.count(), offer.peer(), installed);
            return CheckpointFile.read(installed, settings.shards().size());
        } catch (final AggregationException e) {
            LOG.warn("The copy of checkpoint {} of the peer {} is thrown away: {}", offer.count(), offer.peer(),
                    e.getMessage());
            return null;
        } finally {
            try {
                Files.deleteIfExists(target);
            } catch (final IOException e) {
                LOG.warn("Cannot remove {}", target, e);
            }
        }
    }

    private boolean copy(final Offer offer, final Subscription answers, final String answerChannel,
            final Path target) {
        long id = ask(offer.peer(), CheckpointCopy.ASK_FILE, offer.count(), answerChannel);
        if (id < 0) {
            return false;
        }
        try (FileChannel file = FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            Chunks chunks = new Chunks(id, offer.length(), file);
            receive(chunks, answers, offer.length());
            file.force(true);
            return chunks.written == offer.length() && !chunks.failed;
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot write " + target, e);
        }
    }

    /// Takes a copy's chunks as they arrive, until the file is whole, a chunk fails it, or none has
    /// come for a while.
    private void receive(final Chunks chunks, final Subscription answers, final long length) {
        FragmentAssembler assembler = new FragmentAssembler(chunks);
        long deadline = System.nanoTime() + CHUNK_NANOS;
        while (chunks.written < length && !chunks.failed && !stopping.getAsBoolean()
                && System.nanoTime() - deadline < 0) {
            long before = chunks.written;
            if (answers.poll(assembler, 16) == 0) {
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(200));
            }
            if (chunks.written > before) {
                deadline = System.nanoTime() + CHUNK_NANOS;
            }
        }
    }

    /// Writes the chunks of one copy to its file, in order.
    static final class Chunks implements FragmentHandler {
        private final long id;
        private final long length;
        private final FileChannel file;
        private long written;
        private boolean failed;

        Chunks(final long idArg, final long lengthArg, final FileChannel fileArg) {
            this.id = idArg;
            this.length = lengthArg;
            this.file = fileArg;
        }

        long written() {
            return written;
        }

        boolean failed() {
            return failed;
        }

        @Override
        public void onFragment(final DirectBuffer buffer, final int offset, final int fragmentLength,
                final @Nullable Header header) {
            if (buffer.getLong(offset + CheckpointCopy.CORRELATION_OFFSET) != id || failed) {
                return;
            }
            if (buffer.getInt(offset + CheckpointCopy.TYPE_OFFSET) != CheckpointCopy.CHUNK
                    || buffer.getLong(offset + CheckpointCopy.CHUNK_OFFSET_OFFSET) != written
                    || buffer.getLong(offset + CheckpointCopy.LENGTH_OFFSET) != length) {
                failed = true; // "none" (the file was thinned away), or a chunk out of place
                return;
            }
            byte[] bytes = new byte[buffer.getInt(offset + CheckpointCopy.CHUNK_BYTES_OFFSET)];
            buffer.getBytes(offset + CheckpointCopy.CHUNK_BYTES_OFFSET + Integer.BYTES, bytes);
            try {
                file.write(ByteBuffer.wrap(bytes));
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
            written += bytes.length;
        }
    }

    /// Tries a copied checkpoint: a reader for each of its places, applying nothing, read to the
    /// end of the recording as it was when the reader was opened.
    ///
    /// @return whether the trial passed; it waits, with no time limit, while it has no answer
    private boolean trial(final CheckpointFile.Heading heading, final Offer offer) {
        List<ShardReader> readers = new ArrayList<>();
        try {
            for (int shard = 0; shard < heading.places().size(); shard++) {
                Place place = heading.places().get(shard);
                if (place == null) {
                    continue;
                }
                int number = shard;
                readers.add(new ShardReader(shard, settings.shards().get(shard), aeron, settings,
                    () -> leader.applyAsInt(number), () -> place, (at, buffer, offset, length, entry) -> { },
                    (startedShard, firstRecordNumber) -> { }));
            }
            while (!stopping.getAsBoolean()) {
                boolean all = true;
                long now = System.nanoTime();
                for (final ShardReader reader : readers) {
                    reader.doWork(now);
                    if (reader.everyMemberBehind()) {
                        LOG.warn("Checkpoint {} of the peer {} is thrown away: no follower's recording holds its "
                                + "place any more", offer.count(), offer.peer());
                        return false;
                    }
                    // Each shard on a reader that serves it now: one that was caught up with and has
                    // since lost its member has verified nothing that still holds.
                    all &= reader.caughtUp() && reader.waiting() == ShardReader.Waiting.NO;
                    if (reader.waiting() != ShardReader.Waiting.NO) {
                        waitingFor.accept("the trial of a copied checkpoint: " + reader.waitingFor());
                    }
                }
                if (all) {
                    return true;
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            return false;
        } catch (final OutputRecordingException | ClientBlockException e) {
            LOG.warn("Checkpoint {} of the peer {} is thrown away: {}", offer.count(), offer.peer(), e.getMessage());
            return false;
        } finally {
            readers.forEach(CloseHelper::quietClose);
        }
    }
}
