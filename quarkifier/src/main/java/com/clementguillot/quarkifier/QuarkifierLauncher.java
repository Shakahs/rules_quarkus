package com.clementguillot.quarkifier;

import com.google.devtools.build.lib.worker.ProtoWorkerMessageProcessor;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkRequestCallback;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkRequestHandlerBuilder;
import java.io.IOException;
import java.util.Arrays;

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
      try (var handler = new WorkRequestHandlerBuilder(new WorkRequestCallback((request, writer) -> {
        writer.printf("Quarkifier worker request: %d arguments, %d input digests%n",
            request.getArgumentsCount(), request.getInputsCount());
        var command = QuarkifierCommand.createCommandLine();
        AssembleModelCommand assembler = command.getSubcommands().get("assemble-model").getCommand();
        assembler.setInputDigests(request.getInputsList());
        command.setOut(writer);
        command.setErr(writer);
        return command.execute(request.getArgumentsList().toArray(String[]::new));
      }), System.err, new ProtoWorkerMessageProcessor(System.in, System.out)).build()) {
        handler.processRequests();
      }
      return;
    }
    int exitCode = QuarkifierCommand.createCommandLine().execute(args);
    System.exit(exitCode);
  }
}
