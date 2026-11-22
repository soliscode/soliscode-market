/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.context.TestExecutionListener;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.context.support.DirtiesContextTestExecutionListener;

import com.soliscode.market.session.MarketStateManager;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/// T-0381 — a shared Topology-A venue that does not take the clients' logons fails the rest of
/// its class at once and is replaced after it.
@Tag("unit")
class SharedVenueRecoveryListenerTest {

    private final ConfigurableEnvironment env = mock(ConfigurableEnvironment.class);
    private final MarketStateManager marketState = mock(MarketStateManager.class);
    private final MediaDriver driver = mock(MediaDriver.class);
    private final ConfigurableApplicationContext ctx = mock(ConfigurableApplicationContext.class);
    private final TopologyASystemTest test = new TopologyASystemTest() { };

    @AfterEach
    void forgetTheFailure() {
        TopologyASystemTest.takeFailedVenue(env);
    }

    @Test
    @DisplayName("after a failed rebuild the class's later tests fail at once with its cause")
    void afterAFailedRebuildTheClasssLaterTestsFailAtOnceWithItsCause() {
        doThrow(new RuntimeException("Timed out waiting for Logon ack from MARKET")).when(marketState).open();

        assertThatThrownBy(() -> test.ensureClients(env, marketState, driver, ctx, null))
                .hasMessage("Timed out waiting for Logon ack from MARKET");
        assertThatThrownBy(() -> test.ensureClients(env, marketState, driver, ctx, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("T-0381")
                .hasMessageContaining("Timed out waiting for Logon ack from MARKET");

        // The second test did not try the venue again.
        verify(marketState, times(1)).open();
    }

    @Test
    @DisplayName("after the class the broken venue's context is marked dirty and the next build tries again")
    void afterTheClassTheBrokenVenuesContextIsMarkedDirtyAndTheNextBuildTriesAgain() {
        doThrow(new RuntimeException("Timed out waiting for Logon ack from MARKET")).when(marketState).open();
        assertThatThrownBy(() -> test.ensureClients(env, marketState, driver, ctx, null));

        TestContext testContext = testContextOf(env);
        new SharedVenueRecoveryListener().afterTestClass(testContext);

        verify(testContext).markApplicationContextDirty(DirtiesContext.HierarchyMode.EXHAUSTIVE);
        assertThatThrownBy(() -> test.ensureClients(env, marketState, driver, ctx, null))
                .hasMessage("Timed out waiting for Logon ack from MARKET");
        verify(marketState, times(2)).open();
    }

    @Test
    @DisplayName("a context whose venue took the logons is left alone")
    void aContextWhoseVenueTookTheLogonsIsLeftAlone() {
        TestContext testContext = testContextOf(env);

        new SharedVenueRecoveryListener().afterTestClass(testContext);

        verify(testContext, never()).markApplicationContextDirty(any());
    }

    @Test
    @DisplayName("a failure against another context does not mark this one dirty")
    void aFailureAgainstAnotherContextDoesNotMarkThisOneDirty() {
        doThrow(new RuntimeException("Timed out waiting for Logon ack from MARKET")).when(marketState).open();
        assertThatThrownBy(() -> test.ensureClients(env, marketState, driver, ctx, null));
        TestContext other = testContextOf(mock(ConfigurableEnvironment.class));

        new SharedVenueRecoveryListener().afterTestClass(other);

        verify(other, never()).markApplicationContextDirty(any());
    }

    @Test
    @DisplayName("every Topology-A test class has the listener beside Spring's default listeners")
    void everyTopologyATestClassHasTheListenerBesideSpringsDefaultListeners() {
        // Builds the listeners only; no context is loaded.
        assertThat(new TestContextManager(ATopologyATest.class).getTestExecutionListeners())
                .extracting(TestExecutionListener::getClass)
                .contains(SharedVenueRecoveryListener.class,
                        DependencyInjectionTestExecutionListener.class,
                        DirtiesContextTestExecutionListener.class);
    }

    /// A subclass as the system tests declare them.
    static class ATopologyATest extends TopologyASystemTest {
    }

    private static TestContext testContextOf(final ConfigurableEnvironment environment) {
        ConfigurableApplicationContext context = mock(ConfigurableApplicationContext.class);
        doReturn(environment).when(context).getEnvironment();
        TestContext testContext = mock(TestContext.class);
        doReturn(true).when(testContext).hasApplicationContext();
        doReturn(context).when(testContext).getApplicationContext();
        doReturn(SharedVenueRecoveryListenerTest.class).when(testContext).getTestClass();
        return testContext;
    }
}
