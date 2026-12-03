/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.FragmentAssembler;
import io.aeron.Subscription;

/// T-0539 (ADR 055, section 8) — answers a peer's requests for this replica's newest checkpoint,
/// on a thread of its own, reading the file from disk: a copy does not stop the replica's reading.
/// A checkpoint's file never changes once it is named, so no lock is needed against the writer; a
/// file that was thinned away between a peer's two requests is answered "none".
///
/// Thread safety: its own thread; [#close] from another.
final class CheckpointServer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CheckpointServer.class);
    private static final long CONNECT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long OFFER_NANOS = TimeUnit.SECONDS.toNanos(10);

    private final Aeron aeron;
    private final CheckpointStore store;
    private final Subscription requests;
    private final Thread thread;
    private final UnsafeBuffer out = new UnsafeBuffer(new byte[CheckpointCopy.CHUNK_BYTES_OFFSET + Integer.BYTES
            + CheckpointCopy.CHUNK_LENGTH]);
    private volatile boolean stopped;
    private long headingOf = -1L;
    private byte[] headingBytes = new byte[0];

    /// Creates the server and starts its thread.
    ///
    /// @param aeronArg the replica's Aeron client
    /// @param endpoint where requests arrive: this host and a port
    /// @param storeArg the replica's checkpoints
    CheckpointServer(final Aeron aeronArg, final String endpoint, final CheckpointStore storeArg) {
        this.aeron = aeronArg;
        this.store = storeArg;
        this.requests = aeronArg.addSubscription(CheckpointCopy.channel(endpoint), CheckpointCopy.STREAM_ID);
        this.thread = new Thread(this::run, "aggregation-checkpoint-server");
        thread.setDaemon(true);
        thread.start();
    }

    private void run() {
        FragmentAssembler assembler = new FragmentAssembler((buffer, offset, length, header) -> {
            try {
                answer(buffer, offset, length);
            } catch (final RuntimeException | IOException e) {
                LOG.warn("A peer's request for a checkpoint was not answered", e);
            }
        });
        while (!stopped) {
            if (requests.poll(assembler, 1) == 0) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
        }
    }

    private void answer(final DirectBuffer buffer, final int offset, final int length) throws IOException {
        if (length < CheckpointCopy.ANSWER_CHANNEL_OFFSET + Integer.BYTES
                || buffer.getInt(offset + CheckpointCopy.TYPE_OFFSET) != CheckpointCopy.REQUEST) {
            return; // not a request of this venue: nothing names where to answer
        }
        String channel = buffer.getStringAscii(offset + CheckpointCopy.ANSWER_CHANNEL_OFFSET);
        int stream = buffer.getInt(offset + CheckpointCopy.ANSWER_STREAM_OFFSET);
        try (ExclusivePublication answer = aeron.addExclusivePublication(channel, stream)) {
            if (!connected(answer)) {
                return;
            }
            out.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.NONE);
            out.putLong(CheckpointCopy.CORRELATION_OFFSET, buffer.getLong(offset + CheckpointCopy.CORRELATION_OFFSET));
            if (buffer.getInt(offset + CheckpointCopy.VERSION_OFFSET) != CheckpointFile.FORMAT_VERSION) {
                out.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.OTHER_VERSION);
                out.putInt(CheckpointCopy.ANSWER_BODY_OFFSET, CheckpointFile.FORMAT_VERSION);
                offer(answer, CheckpointCopy.ANSWER_BODY_OFFSET + Integer.BYTES);
            } else if (buffer.getInt(offset + CheckpointCopy.ASK_OFFSET) == CheckpointCopy.ASK_HEADING) {
                heading(answer);
            } else {
                file(answer, buffer.getLong(offset + CheckpointCopy.WANTED_OFFSET));
            }
        }
    }

    /// Waits for the requester to be connected to its answer.
    private boolean connected(final ExclusivePublication answer) {
        long deadline = System.nanoTime() + CONNECT_NANOS;
        while (!answer.isConnected() && !stopped && System.nanoTime() - deadline < 0) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return answer.isConnected();
    }

    private void heading(final ExclusivePublication answer) throws IOException {
        Map.Entry<Long, Path> newest = store.checkpoints().lastEntry();
        if (newest == null) {
            offer(answer, CheckpointCopy.ANSWER_BODY_OFFSET);
            return;
        }
        if (headingOf != newest.getKey()) {
            // Read and checked once for a checkpoint: a file never changes once it is named, and a
            // replica that waits for a silent peer asks every peer again every few seconds.
            headingBytes = CheckpointFile.headingBytes(newest.getValue());
            headingOf = newest.getKey();
        }
        byte[] heading = headingBytes;
        out.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.HEADING);
        out.putLong(CheckpointCopy.COUNT_OFFSET, newest.getKey());
        out.putLong(CheckpointCopy.LENGTH_OFFSET, Files.size(newest.getValue()));
        out.putInt(CheckpointCopy.HEADING_BYTES_OFFSET, heading.length);
        out.putBytes(CheckpointCopy.HEADING_BYTES_OFFSET + Integer.BYTES, heading);
        offer(answer, CheckpointCopy.HEADING_BYTES_OFFSET + Integer.BYTES + heading.length);
    }

    private void file(final ExclusivePublication answer, final long wanted) throws IOException {
        Path file = store.checkpoints().get(wanted);
        if (file == null) {
            offer(answer, CheckpointCopy.ANSWER_BODY_OFFSET); // thinned away since its heading was sent
            return;
        }
        long size = Files.size(file);
        out.putInt(CheckpointCopy.TYPE_OFFSET, CheckpointCopy.CHUNK);
        out.putLong(CheckpointCopy.COUNT_OFFSET, wanted);
        out.putLong(CheckpointCopy.LENGTH_OFFSET, size);
        try (InputStream in = Files.newInputStream(file)) {
            if (chunks(answer, in, size)) {
                LOG.info("Sent checkpoint {} ({} bytes) to a peer", wanted, size);
            }
        }
    }

    /// Sends a file's bytes in chunks.
    ///
    /// @return whether all of it was sent: not if the requester stopped taking it, or the file is
    ///         shorter than it was (the peer's copy then fails its check)
    private boolean chunks(final ExclusivePublication answer, final InputStream in, final long size)
            throws IOException {
        byte[] chunk = new byte[CheckpointCopy.CHUNK_LENGTH];
        long sent = 0;
        boolean going = true;
        while (going && sent < size) {
            int read = in.readNBytes(chunk, 0, chunk.length);
            out.putLong(CheckpointCopy.CHUNK_OFFSET_OFFSET, sent);
            out.putInt(CheckpointCopy.CHUNK_BYTES_OFFSET, read);
            out.putBytes(CheckpointCopy.CHUNK_BYTES_OFFSET + Integer.BYTES, chunk, 0, read);
            going = read > 0 && offer(answer, CheckpointCopy.CHUNK_BYTES_OFFSET + Integer.BYTES + read);
            sent += read;
        }
        return going;
    }

    private boolean offer(final ExclusivePublication answer, final int length) {
        long deadline = System.nanoTime() + OFFER_NANOS;
        while (answer.offer(out, 0, length) < 0) {
            if (stopped || System.nanoTime() - deadline > 0) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100));
        }
        return true;
    }

    @Override
    public void close() {
        stopped = true;
        try {
            thread.join(TimeUnit.SECONDS.toMillis(5));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        CloseHelper.quietClose(requests);
    }
}
