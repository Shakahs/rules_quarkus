package com.clementguillot.quarkifier;

import com.google.devtools.build.lib.worker.ProtoWorkerMessageProcessor;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkRequestCallback;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkRequestHandlerBuilder;
import io.quarkus.bootstrap.logging.InitialConfigurator;
import io.quarkus.bootstrap.logging.QuarkusDelayedHandler;
import java.io.IOException;
import java.util.Arrays;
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

  public static void main(String... args) throws IOException {
    System.setProperty(JUL_MANAGER_PROPERTY, JBOSS_LOG_MANAGER);
    if (Arrays.asList(args).contains("--persistent_worker")) {
      // Standard output carries the worker protocol's responses: no console handler writes there.
      try (var handler = new WorkRequestHandlerBuilder(new WorkRequestCallback((request, writer) -> {
        writer.printf("Quarkifier worker request: %d arguments, %d input digests%n",
            request.getArgumentsCount(), request.getInputsCount());
        var command = QuarkifierCommand.createCommandLine();
        AssembleModelCommand assembler = command.getSubcommands().get("assemble-model").getCommand();
        assembler.setInputDigests(request.getInputsList());
        PlanTestSessionCommand planner =
            command.getSubcommands().get("plan-test-session").getCommand();
        planner.setInputDigests(request.getInputsList());
        command.setOut(writer);
        command.setErr(writer);
        return command.execute(request.getArgumentsList().toArray(String[]::new));
      }), System.err, new ProtoWorkerMessageProcessor(System.in, System.out)).build()) {
        handler.processRequests();
      }
      return;
    }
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
