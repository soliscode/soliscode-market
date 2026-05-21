package com.soliscode.market.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.admin.fix.AdminFIXAcceptor;

/// Standalone entry point for market-admin in Topology B/C (separate process).
///
/// In Topology A, market-admin components are embedded in the market-app process
/// via AdminConfiguration. In Topology B/C, this class is the main entry point
/// for the admin-only process that serves the REST and FIX admin interfaces.
///
/// This class carries no Spring annotations — it is instantiated by AdminConfiguration
/// in market-app (Topology A) or by the Topology B/C Bootstrap (separate JVM).
public class AdminApplication {

    private static final Logger log = LoggerFactory.getLogger(AdminApplication.class);

    @SuppressWarnings({"UnusedVariable", "unused"}) // wired so Spring instantiates and exposes via HTTP
    private final AdminCommandRouter router;
    @SuppressWarnings({"UnusedVariable", "unused"}) // wired so Spring instantiates the REST controller bean
    private final AdminRestController restController;
    private final AdminFIXAcceptor fixAcceptor;
    private final AdminStartupChecker startupChecker;

    /// Creates the admin application with all required collaborators.
    ///
    /// @param routerArg routes admin commands to target transports
    /// @param restControllerArg the REST controller bean
    /// @param fixAcceptorArg the FIX acceptor for admin sessions
    /// @param startupCheckerArg runs startup validation checks
    public AdminApplication(
            final AdminCommandRouter routerArg,
            final AdminRestController restControllerArg,
            final AdminFIXAcceptor fixAcceptorArg,
            final AdminStartupChecker startupCheckerArg) {
        this.router = routerArg;
        this.restController = restControllerArg;
        this.fixAcceptor = fixAcceptorArg;
        this.startupChecker = startupCheckerArg;
    }

    /// Starts the admin application: runs startup checks, starts the FIX acceptor.
    /// The REST controller is started by the Spring Boot web server in market-app.
    public void start() {
        log.info("AdminApplication starting");
        startupChecker.check();
        fixAcceptor.start();
        log.info("AdminApplication started");
    }

    /// Stops the admin application.
    public void stop() {
        log.info("AdminApplication stopping");
        fixAcceptor.stop();
        log.info("AdminApplication stopped");
    }
}
