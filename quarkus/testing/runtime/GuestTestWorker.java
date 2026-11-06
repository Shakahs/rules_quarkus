package com.clementguillot.quarkifier.testing.runtime;

import com.google.common.base.Suppliers;
import com.github.stefanbirkner.systemlambda.SystemLambda;
import com.google.devtools.build.lib.worker.ProtoWorkerMessageProcessor;
import com.google.devtools.build.lib.worker.WorkRequestHandler;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkRequestCallback;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkRequestHandlerBuilder;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkerMessageProcessor;
import com.google.devtools.build.lib.worker.WorkerProtocol.WorkRequest;
import com.google.devtools.build.lib.worker.WorkerProtocol.WorkResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.management.ManagementFactory;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;
import org.junit.platform.console.command.SessionConsoleCommand;

/** A guest-local worker whose JUnit session outlives individual action connections. */
public final class GuestTestWorker implements AutoCloseable {
  private final SocketMessageProcessor messages;

  public GuestTestWorker(Path endpoint) throws IOException {
    messages = new SocketMessageProcessor(endpoint);
  }

  public static void main(String[] arguments) throws IOException {
    if (arguments.length < 2) {
      throw new IllegalArgumentException("Expected serve|execute|probe|stop, socket path, and test arguments");
    }
    Path endpoint = Path.of(arguments[1]);
    switch (arguments[0]) {
      case "probe" -> {
        try (SocketChannel connection = SocketChannel.open(StandardProtocolFamily.UNIX)) {
          connection.connect(UnixDomainSocketAddress.of(endpoint));
        } catch (IOException unavailable) {
          System.exit(1);
        }
      }
      case "serve" -> {
        try (GuestTestWorker worker = new GuestTestWorker(endpoint)) {
          Thread servingThread = Thread.currentThread();
          Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
              worker.close();
              servingThread.join();
            } catch (IOException failure) {
              failure.printStackTrace(System.err);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          }, "quarkus-test-worker-shutdown"));
          worker.processRequests();
        }
      }
      case "execute" -> {
        WorkResponse response = executeRequest(endpoint, List.of(arguments).subList(2, arguments.length));
        System.out.print(response.getOutput());
        System.exit(response.getExitCode());
      }
      case "stop" -> {
        WorkResponse response = executeRequest(endpoint, List.of("--shutdown-worker"));
        System.out.print(response.getOutput());
        System.exit(response.getExitCode());
      }
      default -> throw new IllegalArgumentException("Unknown guest worker operation: " + arguments[0]);
    }
  }

  /** Runs until the endpoint is closed; the upstream handler owns execution and output capture. */
  public void processRequests() throws IOException {
    // Quarkus initializes console/logging references while opening a JUnit session.
    // Open it only after the upstream handler has installed its process-wide streams.
    Supplier<SessionConsoleCommand> session = Suppliers.memoize(SessionConsoleCommand::new);
    try (WorkRequestHandler handler =
            new WorkRequestHandlerBuilder(
                    new WorkRequestCallback(
                        (request, writer) -> executeTestRequest(session, request, writer)),
                    System.err,
                    messages)
                .build()) {
      handler.processRequests();
    } finally {
      session.get().close();
      messages.finishShutdown();
    }
  }

  private static int executeTestRequest(
      Supplier<SessionConsoleCommand> session, WorkRequest request, PrintWriter writer) {
    try {
      writer.printf("Quarkus test JVM: pid=%d startTime=%d%n",
          ProcessHandle.current().pid(), ManagementFactory.getRuntimeMXBean().getStartTime());
      if (request.getArgumentsCount() < 2
          || !request.getArguments(0).equals("--action-environment")) {
        throw new IllegalArgumentException("Missing action environment in test request");
      }
      Properties environment = new Properties();
      environment.load(new StringReader(request.getArguments(1)));
      var names = new TreeSet<>(System.getenv().keySet());
      names.addAll(environment.stringPropertyNames());
      String[] arguments = request.getArgumentsList().subList(2, request.getArgumentsCount())
          .toArray(String[]::new);
      if (names.isEmpty()) {
        return session.get().execute(writer, writer, arguments);
      }
      String first = names.pollFirst();
      var scope = SystemLambda.withEnvironmentVariable(first, environment.getProperty(first));
      for (String name : names) {
        scope = scope.and(name, environment.getProperty(name));
      }
      return scope.execute(() -> session.get().execute(writer, writer, arguments));
    } catch (Exception failure) {
      failure.printStackTrace(writer);
      return 1;
    }
  }

  /** Sends one ordinary worker request from a fresh Bazel test action. */
  public static WorkResponse executeRequest(Path endpoint, List<String> arguments) throws IOException {
    try (SocketChannel connection = SocketChannel.open(StandardProtocolFamily.UNIX)) {
      connection.connect(UnixDomainSocketAddress.of(endpoint));
      var output = Channels.newOutputStream(connection);
      var request = WorkRequest.newBuilder();
      if (!arguments.equals(List.of("--shutdown-worker"))) {
        Properties environment = new Properties();
        environment.putAll(System.getenv());
        StringWriter serialized = new StringWriter();
        environment.store(serialized, null);
        request.addArguments("--action-environment").addArguments(serialized.toString());
      }
      request.addAllArguments(arguments).build().writeDelimitedTo(output);
      output.flush();
      WorkResponse response = WorkResponse.parseDelimitedFrom(Channels.newInputStream(connection));
      if (response == null || response.getRequestId() != 0 || response.getWasCancelled()) {
        throw new IOException("Guest test worker did not return a completed singleplex response");
      }
      return response;
    }
  }

  @Override
  public void close() throws IOException {
    messages.close();
  }

  /** Adapts action connections to the worker API; singleplex execution stays with its handler. */
  private static final class SocketMessageProcessor implements WorkerMessageProcessor {
    private final Path endpoint;
    private final ServerSocketChannel listener;
    private final ConcurrentLinkedQueue<SocketChannel> responses = new ConcurrentLinkedQueue<>();
    private SocketChannel shutdownConnection;

    private SocketMessageProcessor(Path endpoint) throws IOException {
      this.endpoint = endpoint;
      listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
      try {
        listener.bind(UnixDomainSocketAddress.of(endpoint));
      } catch (IOException failure) {
        listener.close();
        throw failure;
      }
    }

    @Override
    public WorkRequest readWorkRequest() throws IOException {
      while (listener.isOpen()) {
        SocketChannel connection;
        try {
          connection = listener.accept();
        } catch (ClosedChannelException closed) {
          if (!listener.isOpen()) {
            return null;
          }
          throw closed;
        }
        try {
          WorkRequest request = new ProtoWorkerMessageProcessor(
              Channels.newInputStream(connection), Channels.newOutputStream(connection))
              .readWorkRequest();
          if (request == null) {
            connection.close();
            continue;
          }
          if (request.getRequestId() != 0 || request.getCancel()) {
            throw new IOException("Guest test execution requires a non-cancel singleplex request");
          }
          if (request.getArgumentsList().equals(List.of("--shutdown-worker"))) {
            shutdownConnection = connection;
            return null;
          }
          responses.add(connection);
          return request;
        } catch (IOException failure) {
          connection.close();
          throw failure;
        }
      }
      return null;
    }

    @Override
    public void writeWorkResponse(WorkResponse response) throws IOException {
      SocketChannel connection = responses.poll();
      if (connection == null) {
        throw new IOException("No action connection for guest test response");
      }
      try (connection) {
        new ProtoWorkerMessageProcessor(
            Channels.newInputStream(connection), Channels.newOutputStream(connection))
            .writeWorkResponse(response);
      } catch (IOException failure) {
        // Stop accepting work if a result could not be delivered. Never replay a test implicitly.
        listener.close();
        throw failure;
      }
    }

    @Override
    public void close() throws IOException {
      listener.close();
      SocketChannel connection;
      while ((connection = responses.poll()) != null) {
        connection.close();
      }
      Files.deleteIfExists(endpoint);
    }

    private void finishShutdown() throws IOException {
      if (shutdownConnection != null) {
        try (SocketChannel connection = shutdownConnection) {
          var output = Channels.newOutputStream(connection);
          WorkResponse.getDefaultInstance().writeDelimitedTo(output);
          output.flush();
        }
      }
    }
  }
}
