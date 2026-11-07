package com.clementguillot.quarkifier;

import io.quarkus.bootstrap.logging.InitialConfigurator;
import io.quarkus.bootstrap.logging.QuarkusDelayedHandler;
import java.util.logging.Handler;
import java.util.logging.Logger;

/**
 * Main entry point for Quarkifier CLI.
 *
 * <p>Thin shell that delegates to {@link QuarkifierCommand} via picocli. Kept as a separate class
 * so the Bazel {@code java_binary} main_class doesn't change.
 */
public final class QuarkifierLauncher {

  private static final String JUL_MANAGER_PROPERTY = "java.util.logging.manager";
  private static final String JBOSS_LOG_MANAGER = "org.jboss.logmanager.LogManager";

  private QuarkifierLauncher() {}

  public static void main(String... args) {
    System.setProperty(JUL_MANAGER_PROPERTY, JBOSS_LOG_MANAGER);
    activateConsoleLogging();
    int exitCode = QuarkifierCommand.createCommandLine().execute(args);
    System.exit(exitCode);
  }

  /**
   * Sends the Quarkifier's log records to standard output.
   *
   * <p>quarkus-bootstrap-runner gives the root logger Quarkus's delayed handler ({@link
   * InitialConfigurator}), which holds every record until a starting Quarkus application
   * configures logging, and its configurator factory outranks the one that reads {@code
   * logging.properties}. The Quarkifier starts no application, so this activates the delayed
   * handler with Quarkus's default console handler, as Quarkus does when an application fails to
   * start. The root logger is created first: the log context then initializes {@link
   * InitialConfigurator} before anything reads its delayed handler. Initialized the other way
   * round, the log context asks for the root logger's handlers while that handler is still
   * {@code null}, and the root logger keeps none.
   */
  private static void activateConsoleLogging() {
    for (Handler rootHandler : Logger.getLogger("").getHandlers()) {
      if (rootHandler instanceof QuarkusDelayedHandler delayedHandler && !delayedHandler.isActivated()) {
        delayedHandler.setHandlers(new Handler[] {InitialConfigurator.createDefaultHandler()});
      }
    }
  }
}
