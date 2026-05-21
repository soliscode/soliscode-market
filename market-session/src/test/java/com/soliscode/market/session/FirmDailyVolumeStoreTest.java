package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `FirmDailyVolumeStore`: firm-level daily volume.
@Tag("unit")
class FirmDailyVolumeStoreTest {

    private FirmDailyVolumeStore store;

    @BeforeEach
    void setUp() {
        store = new FirmDailyVolumeStore();
    }

    @Test
    void should_createNewRecord_when_firstAccess() {
        DailyVolumeRecord record = store.getOrCreate(10, 100);
        assertThat(record).isNotNull();
        assertThat(record.dailyCumQty()).isZero();
    }

    @Test
    void should_trackFillsPerFirm() {
        store.onFill(10, 100, 50L, 250_000L);
        store.onFill(10, 100, 30L, 150_000L);
        DailyVolumeRecord record = store.getOrCreate(10, 100);
        assertThat(record.dailyCumQty()).isEqualTo(80L);
        assertThat(record.dailyCumNotional()).isEqualTo(400_000L);
    }

    @Test
    void should_isolateByFirmId() {
        store.onFill(10, 100, 50L, 250_000L);
        store.onFill(20, 100, 30L, 150_000L);
        assertThat(store.getOrCreate(10, 100).dailyCumQty()).isEqualTo(50L);
        assertThat(store.getOrCreate(20, 100).dailyCumQty()).isEqualTo(30L);
    }

    @Test
    void should_resetAllRecords() {
        store.onFill(10, 100, 50L, 250_000L);
        store.onFill(20, 200, 30L, 150_000L);
        store.resetAll();
        assertThat(store.getOrCreate(10, 100).dailyCumQty()).isZero();
        assertThat(store.getOrCreate(20, 200).dailyCumQty()).isZero();
    }

    @Test
    void should_resetSingleRecord() {
        store.onFill(10, 100, 50L, 250_000L);
        store.onFill(20, 200, 30L, 150_000L);
        store.reset(10, 100);
        assertThat(store.getOrCreate(10, 100).dailyCumQty()).isZero();
        assertThat(store.getOrCreate(20, 200).dailyCumQty()).isEqualTo(30L);
    }

    @Test
    void should_notThrow_when_resetNonexistentRecord() {
        // no-op
        store.reset(999, 999);
    }

    @Test
    void should_trackSize() {
        assertThat(store.size()).isZero();
        store.getOrCreate(10, 100);
        store.getOrCreate(20, 200);
        assertThat(store.size()).isEqualTo(2);
    }
}
