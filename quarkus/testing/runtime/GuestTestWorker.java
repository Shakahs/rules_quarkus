package com.clementguillot.quarkifier.testing.runtime;

import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import com.google.devtools.build.lib.worker.WorkerProtocol.WorkRequest;
import com.google.devtools.build.lib.worker.WorkerProtocol.WorkResponse;
import java.io.IOException;
import java.io.StringWriter;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

/**
 * Reaches the guest's resident Quarkus test-mode runtime ({@link TestModeRuntimeWorker}) from a
 * Bazel test action, and starts it.
 *
 * <p>The action's operations — sending the runtime the action's request, deleting replaced
 * runtimes' directories — run from this jar alone; only {@code serve}, in the runtime's own JVM,
 * loads Quarkus. The launcher finds a serving runtime by its bound endpoint and recorded pid, so
 * finding one starts no JVM.
 */
public final class GuestTestWorker {
  static final String ACTION_ENVIRONMENT = "--action-environment";

  private GuestTestWorker() {}

  public static void main(String[] arguments) throws Exception {
    if (arguments.length < 2) {
      throw new IllegalArgumentException(
          "Expected serve|execute and a socket path, or delete-runtimes and directories");
    }
    if (arguments[0].equals("delete-runtimes")) {
      // The runtime directories are deleted together, every file on a virtual thread of its own.
      VirtualThreadFileOperations.deleteTrees(
          List.of(arguments).subList(1, arguments.length).stream().map(Path::of).toList());
      return;
    }
    Path endpoint = Path.of(arguments[1]);
    switch (arguments[0]) {
      case "serve" -> {
        if (arguments.length != 3) {
          throw new IllegalArgumentException("Expected serve, socket path and runtime directory");
        }
        TestModeRuntimeWorker.serve(endpoint, Path.of(arguments[2]));
        // A stopped runtime ends its JVM: Quarkus, Vert.x and Testcontainers leave non-daemon
        // threads, which would otherwise keep the stopped runtime's heap resident in the guest.
        System.exit(0);
      }
      case "execute" -> {
        WorkResponse response = executeRequest(endpoint, List.of(arguments).subList(2, arguments.length));
        System.out.print(response.getOutput());
        System.exit(response.getExitCode());
      }
      default -> throw new IllegalArgumentException("Unknown guest worker operation: " + arguments[0]);
    }
  }

  /** Sends one ordinary worker request, with this process's environment, from a test action. */
  public static WorkResponse executeRequest(Path endpoint, List<String> arguments) throws IOException {
    try (SocketChannel connection = SocketChannel.open(StandardProtocolFamily.UNIX)) {
      connection.connect(UnixDomainSocketAddress.of(endpoint));
      var output = Channels.newOutputStream(connection);
      var request = WorkRequest.newBuilder();
      Properties environment = new Properties();
      environment.putAll(System.getenv());
      StringWriter serialized = new StringWriter();
      environment.store(serialized, null);
      request.addArguments(ACTION_ENVIRONMENT).addArguments(serialized.toString());
      request.addAllArguments(arguments).build().writeDelimitedTo(output);
      output.flush();
      WorkResponse response = WorkResponse.parseDelimitedFrom(Channels.newInputStream(connection));
      if (response == null) {
        throw new IOException(
            "The Quarkus test-mode runtime closed the action's connection without a response: it"
                + " ended during the request, and its log of the request follows");
      }
      if (response.getRequestId() != 0 || response.getWasCancelled()) {
        throw new IOException("Guest test worker did not return a completed singleplex response");
      }
      return response;
    }
  }
}
