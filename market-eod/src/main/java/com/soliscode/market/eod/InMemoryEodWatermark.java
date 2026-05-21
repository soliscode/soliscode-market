package com.soliscode.market.eod;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/// In-memory EodWatermark implementation for tests.
///
/// Not suitable for production use -- state is lost on JVM restart.
public class InMemoryEodWatermark implements EodWatermark {

    private final Map<LocalDate, Long> positions = new HashMap<>();

    /// Creates an empty in-memory watermark store.
    public InMemoryEodWatermark() {}

    @Override
    public long lastCommittedPosition(final LocalDate businessDate) {
        return positions.getOrDefault(businessDate, -1L);
    }

    @Override
    public void writeAtomic(final LocalDate businessDate, final long position) {
        positions.put(businessDate, position);
    }
}
