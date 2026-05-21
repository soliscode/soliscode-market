package com.soliscode.market.session;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Durable record of the last matching-layer event log position processed by the session layer.
///
/// Updated after each event batch via `.advance(long)`. Persisted via
/// `FileChannel.force(boolean)` (fdatasync). A corrupt or absent file returns 0 with a WARN
/// (Topology A) or triggers a startup alert (Topology B/C). Missing file is non-fatal in Topology A
/// (no event log).
///
/// Thread safety: session thread (T1) only for `.advance`; startup thread for
/// `.read`.
public final class SessionEventLogWatermark {

    private static final Logger log = LoggerFactory.getLogger(SessionEventLogWatermark.class);
    private static final int RECORD_SIZE = Long.BYTES;

    private final Path filePath;
    private @Nullable FileChannel channel;
    private final ByteBuffer buffer = ByteBuffer.allocate(RECORD_SIZE);

    /// Creates a watermark backed by the given file path.
    ///
    /// @param filePathArg path to the watermark file
    public SessionEventLogWatermark(final String filePathArg) {
        this.filePath = Paths.get(filePathArg);
    }

    /// Opens the watermark file. Must be called before `.read()`
    /// or `.advance`.
    ///
    /// @throws IOException if the file cannot be opened
    public void open() throws IOException {
        channel = FileChannel.open(filePath,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            StandardOpenOption.CREATE);
    }

    /// Reads the current watermark position from disk.
    ///
    /// @return the persisted position, or `0` if the file is absent or corrupt
    public long read() {
        if (channel == null) {
            log.warn("Watermark file not open — returning 0");
            return 0L;
        }
        try {
            buffer.clear();
            channel.position(0);
            int bytesRead = channel.read(buffer);
            if (bytesRead < RECORD_SIZE) {
                log.warn("Watermark file too short ({} bytes) — starting from 0", bytesRead);
                return 0L;
            }
            buffer.flip();
            return buffer.getLong();
        } catch (IOException e) {
            log.warn("Failed to read watermark file — starting from 0", e);
            return 0L;
        }
    }

    /// Persists the new watermark position to disk with fsync.
    ///
    /// @param position the new event log position
    /// @throws WatermarkFsyncException if the write or fsync fails (session process must terminate)
    public void advance(final long position) {
        if (channel == null) {
            return;
        }
        try {
            buffer.clear();
            buffer.putLong(position);
            buffer.flip();
            channel.position(0);
            channel.write(buffer);
            channel.force(true);
        } catch (IOException e) {
            throw new WatermarkFsyncException("Failed to persist watermark " + position, e);
        }
    }

    /// Closes the underlying file channel.
    public void close() {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException e) {
                log.warn("Failed to close watermark file channel", e);
            }
        }
    }

    /// Thrown when writing or fsyncing the watermark fails. The session process must terminate
    /// to avoid event loss (requirement SL-02).
    public static final class WatermarkFsyncException extends RuntimeException {
        /// Creates an exception with the given message and cause.
        ///
        /// @param message the detail message
        /// @param cause the underlying I/O failure
        public WatermarkFsyncException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }
}
