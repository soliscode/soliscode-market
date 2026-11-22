/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.matching.MatchingInstruments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// The small helpers of the topology base classes: ports, boot jars, trading-state restore and
/// the shared-resource steps.
@Tag("unit")
class SupportUtilitiesTest {

    @Test
    void theForkNumberIsTheFirstPositiveIntegerPropertyOrOne() {
        assertThat(SharedPortAllocator.forkNumber(Map.of("surefire.forkNumber", " 3 ")::get)).isEqualTo(3);
        assertThat(SharedPortAllocator.forkNumber(Map.of("forkNumber", "2")::get)).isEqualTo(2);
        assertThat(SharedPortAllocator.forkNumber(
                Map.of("surefire.forkNumber", "${surefire.forkNumber}", "forkNumber", "4")::get)).isEqualTo(4);
        assertThat(SharedPortAllocator.forkNumber(Map.of("surefire.forkNumber", "0", "forkNumber", " ")::get))
                .isEqualTo(1);
        assertThat(SharedPortAllocator.forkNumber(Map.<String, String>of()::get)).isEqualTo(1);
    }

    @Test
    void allocatedPortsAreDistinctFreeAndInThisForksRange() throws IOException {
        int first = SharedPortAllocator.allocate();
        int second = SharedPortAllocator.allocate();

        assertThat(second).isNotEqualTo(first);
        assertThat(first).isBetween(50_000, 65_535);
        try (ServerSocket bound = new ServerSocket(second)) {
            assertThat(bound.getLocalPort()).isEqualTo(second);
        }
    }

    @Test
    void aBootJarIsFoundWhateverItsVersion(@TempDir final Path target) throws IOException {
        Path jar = Files.createFile(target.resolve("market-app-0.1.7-boot.jar"));
        Files.createFile(target.resolve("market-admin-0.1.7-boot.jar"));

        assertThat(BootJars.in(target, "market-app")).isEqualTo(jar.toAbsolutePath().normalize());
    }

    @Test
    void withNoBootJarOrSeveralTheSnapshotPathIsGiven(@TempDir final Path target) throws IOException {
        Path snapshot = target.toAbsolutePath().normalize().resolve("market-app-0.1-SNAPSHOT-boot.jar");
        assertThat(BootJars.in(target, "market-app")).isEqualTo(snapshot);

        Files.createFile(target.resolve("market-app-0.1.7-boot.jar"));
        Files.createFile(target.resolve("market-app-0.1.8-boot.jar"));
        assertThat(BootJars.in(target, "market-app")).isEqualTo(snapshot);

        Path missing = target.resolve("missing");
        assertThat(BootJars.in(missing, "market-app"))
                .isEqualTo(missing.toAbsolutePath().normalize().resolve("market-app-0.1-SNAPSHOT-boot.jar"));
    }

    @Test
    void everyStateHasAPathToContinuousTheTableAllows() {
        assertThat(TradingStateRestore.pathToContinuous(TradingState.CONTINUOUS)).isEmpty();
        assertThat(TradingStateRestore.pathToContinuous(TradingState.CLOSED))
                .containsExactly(TradingState.PRE_OPEN, TradingState.CONTINUOUS);
        assertThat(TradingStateRestore.pathToContinuous(TradingState.POST_CLOSE))
                .containsExactly(TradingState.CLOSED, TradingState.PRE_OPEN, TradingState.CONTINUOUS);
        for (final TradingState auction : new TradingState[] {TradingState.PRE_CLOSE,
                TradingState.CLOSING_AUCTION}) {
            assertThat(TradingStateRestore.pathToContinuous(auction))
                    .containsExactly(TradingState.HALTED, TradingState.CONTINUOUS);
        }
        for (final TradingState direct : new TradingState[] {TradingState.PRE_OPEN, TradingState.OPENING_AUCTION,
                TradingState.INTRADAY_AUCTION, TradingState.HALTED, TradingState.SUSPENDED}) {
            assertThat(TradingStateRestore.pathToContinuous(direct)).containsExactly(TradingState.CONTINUOUS);
        }
    }

    @Test
    void toContinuousSendsThePathsTransitionsInOrder() {
        TradingScheduler scheduler = mock(TradingScheduler.class);
        MatchingInstruments matching = mock(MatchingInstruments.class);
        when(matching.tradingState(7)).thenReturn(TradingState.CLOSED);

        TradingStateRestore.toContinuous(scheduler, matching, 7);

        var order = inOrder(scheduler);
        order.verify(scheduler).transition(7, TradingState.PRE_OPEN, AuctionSubPhase.NONE);
        order.verify(scheduler).transition(7, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        order.verifyNoMoreInteractions();
    }

    @Test
    void toContinuousDoesNothingForAnInstrumentMatchingDoesNotHold() {
        TradingScheduler scheduler = mock(TradingScheduler.class);

        TradingStateRestore.toContinuous(scheduler, mock(MatchingInstruments.class), 9);

        verifyNoInteractions(scheduler);
    }

    @Test
    void orStartStartsOnlyWhenThereIsNone() {
        assertThat(SharedResources.orStart("held", () -> "new")).isEqualTo("held");
        assertThat(SharedResources.orStart(null, () -> "new")).isEqualTo("new");
    }

    @Test
    void stopQuietlyStopsWhatThereIsAndSwallowsTheFailure() {
        List<String> stopped = new ArrayList<>();

        assertThat(SharedResources.stopQuietly("a", stopped::add)).isNull();
        assertThat(SharedResources.<String>stopQuietly(null, stopped::add)).isNull();
        assertThat(SharedResources.stopQuietly("b", r -> {
            throw new IllegalStateException("already gone");
        })).isNull();

        assertThat(stopped).containsExactly("a");
    }

    @Test
    void stopAllQuietlyStopsEachEvenAfterAFailureAndEmptiesTheCollection() {
        List<String> resources = new ArrayList<>(List.of("a", "bad", "c"));
        List<String> stopped = new ArrayList<>();

        SharedResources.stopAllQuietly(resources, r -> {
            if ("bad".equals(r)) {
                throw new IllegalStateException(r);
            }
            stopped.add(r);
        });

        assertThat(stopped).containsExactly("a", "c");
        assertThat(resources).isEmpty();
    }

    @Test
    void keepIfStopsAndDropsAResourceThatFailsTheCheck() {
        List<String> stopped = new ArrayList<>();

        assertThat(SharedResources.keepIf("ok", r -> true, stopped::add)).isEqualTo("ok");
        assertThat(SharedResources.keepIf("wedged", r -> false, stopped::add)).isNull();
        assertThat(SharedResources.<String>keepIf(null, r -> false, stopped::add)).isNull();

        assertThat(stopped).containsExactly("wedged");
    }

    @Test
    void closeClosesWhatThereIsAndLetsTheFailureThrough() {
        List<String> closed = new ArrayList<>();

        assertThat(SharedResources.close("ctx", closed::add)).isNull();
        assertThat(SharedResources.<String>close(null, closed::add)).isNull();
        assertThat(closed).containsExactly("ctx");
        assertThatThrownBy(() -> SharedResources.close("ctx", r -> {
            throw new IllegalStateException("close failed");
        })).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aBundleIsReusedOnlyWhenBuiltAgainstThisContextAndItsCanaryPasses() {
        Object context = new Object();
        Object other = new Object();

        assertThat(SharedResources.reusable(true, context, context, "oe", c -> true)).isTrue();
        assertThat(SharedResources.reusable(true, context, context, null, c -> false)).isTrue();
        assertThat(SharedResources.reusable(true, context, context, "oe", c -> false)).isFalse();
        assertThat(SharedResources.reusable(true, other, context, "oe", c -> true)).isFalse();
        assertThat(SharedResources.reusable(true, null, context, "oe", c -> true)).isFalse();
        assertThat(SharedResources.reusable(false, context, context, "oe", c -> true)).isFalse();
    }
}
