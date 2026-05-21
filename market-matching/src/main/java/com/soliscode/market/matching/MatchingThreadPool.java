package com.soliscode.market.matching;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Creates and manages the fixed-size pool of matching threads.
///
/// Each thread runs the event loop of its assigned `InstrumentProcessor`.
/// Instrument assignment is `instrumentId % poolSize`, determined at startup.
///
/// Thread safety: startup/shutdown methods are not thread-safe; call from a
/// single orchestration thread (Spring lifecycle or main thread).
public final class MatchingThreadPool {

    private static final Logger log = LoggerFactory.getLogger(MatchingThreadPool.class);

    private final Thread[] threads;
    private final InstrumentProcessor[] processors;
    private final int poolSize;

    /// Creates a matching thread pool.
    ///
    /// @param poolSizeArg number of matching threads to create
    /// @param processorsArg processors (length must equal `poolSize`)
    public MatchingThreadPool(final int poolSizeArg, final InstrumentProcessor[] processorsArg) {
        if (poolSizeArg <= 0) {
            throw new IllegalArgumentException("poolSize must be positive");
        }
        if (processorsArg.length != poolSizeArg) {
            throw new IllegalArgumentException(
                "processors.length (" + processorsArg.length + ") must equal poolSize (" + poolSizeArg + ")");
        }
        this.poolSize   = poolSizeArg;
        this.processors = processorsArg;
        this.threads    = new Thread[poolSizeArg];
    }

    /// Starts all matching threads. Each thread runs its `InstrumentProcessor` event loop.
    public void start() {
        for (int i = 0; i < poolSize; i++) {
            final int idx = i;
            threads[i] = new Thread(processors[i], "matching-" + i);
            threads[i].setDaemon(false);
            threads[i].start();
            log.info("Started matching thread {} (processor index {})", threads[i].getName(), idx);
        }
    }

    /// No-arg stop for Spring `destroyMethod` wiring. Delegates to
    /// `shutdown(5_000)` with a five-second per-thread timeout.
    public void stop() {
        shutdown(5_000);
    }

    /// Signals all threads to stop and waits for them to exit.
    ///
    /// @param timeoutMs maximum wait time per thread in milliseconds
    public void shutdown(final long timeoutMs) {
        for (InstrumentProcessor processor : processors) {
            if (processor != null) {
                processor.stop();
            }
        }
        for (int i = 0; i < poolSize; i++) {
            if (threads[i] != null) {
                try {
                    threads[i].join(timeoutMs);
                    if (threads[i].isAlive()) {
                        log.warn("Matching thread {} did not stop within {}ms", threads[i].getName(), timeoutMs);
                        threads[i].interrupt();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.warn("Interrupted while waiting for matching thread {} to stop",
                            threads[i].getName());
                }
            }
        }
    }
}
