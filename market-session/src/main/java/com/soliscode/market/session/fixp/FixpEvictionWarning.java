package com.soliscode.market.session.fixp;

import org.agrona.DirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// [FixpEvictionListener#warning]: a WARN naming the configured session and the number.
///
/// Thread safety: stateless.
final class FixpEvictionWarning implements FixpEvictionListener {

    static final FixpEvictionWarning INSTANCE = new FixpEvictionWarning();

    private static final Logger LOG = LoggerFactory.getLogger(FixpEvictionListener.class);

    private FixpEvictionWarning() {
    }

    @Override
    public void evictedUnsent(final String label, final long seqNo, final DirectBuffer buffer, final int offset,
            final int length) {
        LOG.warn("FIXP {}: message {} evicted from retention before any connection wrote it", label, seqNo);
    }
}
