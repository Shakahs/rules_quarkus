package com.clementguillot.quarkifier.testing;

import com.google.devtools.build.lib.worker.ProtoWorkerMessageProcessor;
import com.google.devtools.build.lib.worker.WorkRequestHandler;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkRequestCallback;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkRequestHandlerBuilder;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Checks that a remote worker's files are available before its process exits. */
public final class RemoteWorkerTransportProbe {
  private static final String WORKER_INSTANCE = UUID.randomUUID().toString();

  private RemoteWorkerTransportProbe() {}

  public static void main(String[] args) throws IOException {
    if (Arrays.asList(args).contains("--persistent_worker")) {
      WorkRequestHandler handler =
          new WorkRequestHandlerBuilder(
                  new WorkRequestCallback(
                      (request, output) -> writeRequestOutput(request.getArgumentsList(), output)),
                  System.err,
                  new ProtoWorkerMessageProcessor(System.in, System.out))
              .build();
      System.setOut(System.err);
      handler.processRequests();
    } else if (args.length == 3 && args[0].equals("verify")) {
      String firstWorker = readRequestOutput(Path.of(args[1]), "first_request");
      String secondWorker = readRequestOutput(Path.of(args[2]), "second_request");
      System.out.println("Both worker requests published their declared files.");
      System.out.println("First worker instance: " + firstWorker);
      System.out.println("Second worker instance: " + secondWorker);
      System.out.println("Same worker instance: " + firstWorker.equals(secondWorker));
    } else {
      throw new IllegalArgumentException("Expected --persistent_worker or verify <first> <second>");
    }
  }

  private static int writeRequestOutput(List<String> arguments, PrintWriter output) {
    if (arguments.size() != 2) {
      output.println("Expected an output path and a request name");
      return 1;
    }
    try {
      Path requestOutput = Path.of(arguments.get(0));
      Files.createDirectories(requestOutput.toAbsolutePath().getParent());
      Files.writeString(requestOutput, arguments.get(1) + "\n" + WORKER_INSTANCE + "\n");
      output.println("Published " + requestOutput + " from worker " + WORKER_INSTANCE);
      return 0;
    } catch (IOException failure) {
      failure.printStackTrace(output);
      return 1;
    }
  }

  private static String readRequestOutput(Path requestOutput, String expectedRequest)
      throws IOException {
    List<String> lines = Files.readAllLines(requestOutput);
    if (lines.size() != 2 || !lines.get(0).equals(expectedRequest)) {
      throw new IOException("Incorrect request output in " + requestOutput + ": " + lines);
    }
    UUID.fromString(lines.get(1));
    return lines.get(1);
  }
}
