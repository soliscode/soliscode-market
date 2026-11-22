/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import org.springframework.boot.WebApplicationType;

/// Base class for Topology-C system tests that need the admin REST endpoints
/// reachable over HTTP.
///
/// Extends {@link TopologyCRelaySystemTest} and overrides
/// {@link #primaryWebApplicationType()} to use SERVLET so the embedded
/// Tomcat server starts on {@link #adminServerPort()}. Subclasses get a
/// running primary context with all admin REST controllers accessible at
/// `http://localhost:{adminServerPort()}/admin/...`.
///
/// The admin API key is configured in `application-topology-c-admin-rest.yml`
/// (activated by the "topology-c-admin-rest" profile returned from
/// {@link #extraPrimaryProfiles()}).
public abstract class TopologyCAdminRelaySystemTest extends TopologyCRelaySystemTest {

    /// Creates a TopologyCAdminRelaySystemTest.
    protected TopologyCAdminRelaySystemTest() {}

    @Override
    protected WebApplicationType primaryWebApplicationType() {
        return WebApplicationType.SERVLET;
    }

    @Override
    protected String[] extraPrimaryProfiles() {
        return new String[]{"topology-c-admin-rest"};
    }

    @Override
    protected String[] extraPrimaryArgs() {
        return new String[]{"--server.port=" + adminServerPort()};
    }

    /// Returns the base URL for the admin REST API.
    ///
    /// @param path the path relative to the admin base (e.g. "/admin/instruments")
    /// @return the full URL string
    protected String adminUrl(final String path) {
        return "http://localhost:" + adminServerPort() + path;
    }
}
