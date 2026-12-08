/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestInstanceFactoryContext;
import org.junit.jupiter.api.extension.TestInstancePreConstructCallback;

/// ADR 065 (T-0310), box 1: a test class that drives the RFQ engine through commands runs with this extension.
/// Each engine the test makes logs its commands; after each test that passed, the log is replayed into a new
/// engine and every event and the state are compared with the run's ([RfqReplayCheck]). The check begins
/// before the test's instance is made, so an engine made in a field's initializer is checked too.
final class RfqReplayExtension implements TestInstancePreConstructCallback, AfterEachCallback {

    /// A test whose run cannot be replayed on purpose (it changes the log or the journal behind the engine's
    /// back, or expects a start to be refused); the reason says which.
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    @interface NotReplayed {
        /// Why the run is not replayed.
        ///
        /// @return the reason
        String value();
    }

    @Override
    public void preConstructTestInstance(final TestInstanceFactoryContext factoryContext,
                                         final ExtensionContext context) {
        RfqReplayCheck.begin();
    }

    @Override
    public void afterEach(final ExtensionContext context) {
        RfqReplayCheck check = RfqReplayCheck.end();
        if (check == null || context.getExecutionException().isPresent()
                || context.getRequiredTestMethod().isAnnotationPresent(NotReplayed.class)) {
            return;
        }
        check.verify();
    }
}
