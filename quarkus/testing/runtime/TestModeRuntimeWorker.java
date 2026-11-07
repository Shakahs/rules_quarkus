package com.clementguillot.quarkifier.testing.runtime;

import com.github.stefanbirkner.systemlambda.SystemLambda;
import com.google.devtools.build.lib.worker.ProtoWorkerMessageProcessor;
import com.google.devtools.build.lib.worker.WorkRequestHandler;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkRequestCallback;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkRequestHandlerBuilder;
import com.google.devtools.build.lib.worker.WorkRequestHandler.WorkerMessageProcessor;
import com.google.devtools.build.lib.worker.WorkerProtocol.WorkRequest;
import com.google.devtools.build.lib.worker.WorkerProtocol.WorkResponse;
import com.sun.management.HotSpotDiagnosticMXBean;
import io.quarkus.dev.testing.results.TestClassResultInterface;
import io.quarkus.dev.testing.results.TestResultInterface;
import io.quarkus.dev.testing.results.TestRunResultsInterface;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringReader;
import java.lang.management.ManagementFactory;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * The guest's resident Quarkus test-mode runtime ({@link QuarkusTestModeRuntime}), serving one
 * request per Bazel test action over a Unix socket with the upstream worker protocol and its {@link
 * WorkRequestHandler}.
 *
 * <p>A request names what the action's {@code test-runtime} step prepared (its session, and whether
 * the session is new), the tests the action selects, and where the action's JUnit reports go. The
 * action's environment travels with it and is the process environment while the request runs.
 */
final class TestModeRuntimeWorker implements AutoCloseable {
  private static final String REQUEST = "--request";
  private static final String SELECTION = "--selection";
  private static final String REPORTS_DIRECTORY = "--reports-dir";
  private static final DateTimeFormatter UTC_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private final SocketMessageProcessor messages;
  private final QuarkusTestModeRuntime runtime;

  /** The runtime's log, which the launcher shows each request's part of. */
  private final PrintStream runtimeLogOutput = System.out;

  private final PrintStream runtimeLogErrors = System.err;

  private TestModeRuntimeWorker(Path endpoint, Path runtimeDirectory) throws IOException {
    messages = new SocketMessageProcessor(endpoint);
    runtime = new QuarkusTestModeRuntime(runtimeDirectory);
  }

  /** Serves requests on {@code endpoint} until the runtime is stopped. */
  static void serve(Path endpoint, Path runtimeDirectory) throws Exception {
    try (TestModeRuntimeWorker worker = new TestModeRuntimeWorker(endpoint, runtimeDirectory)) {
      Thread servingThread = Thread.currentThread();
      Thread stopServingOnShutdown = new Thread(() -> {
        try {
          worker.messages.close();
          servingThread.join();
        } catch (IOException failure) {
          failure.printStackTrace(System.err);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }, "quarkus-test-worker-shutdown");
      Runtime.getRuntime().addShutdownHook(stopServingOnShutdown);
      worker.processRequests();
      // Serving has ended: the caller exits the JVM from this thread, which the hook would join.
      Runtime.getRuntime().removeShutdownHook(stopServingOnShutdown);
    }
  }

  /** Runs until the endpoint is closed; the upstream handler owns execution and output capture. */
  private void processRequests() throws IOException {
    try (WorkRequestHandler handler =
            new WorkRequestHandlerBuilder(
                    new WorkRequestCallback(this::executeTestRequest), System.err, messages)
                .build()) {
      handler.processRequests();
    }
  }

  private int executeTestRequest(WorkRequest request, PrintWriter writer) {
    // WorkRequestHandler captures System.out and System.err into the response while a request
    // runs, which keeps a stdio worker's protocol stream clean. This worker's protocol is its
    // socket, and the launcher shows each request's part of the runtime log, so the request writes
    // to that log instead: what Quarkus prints before it ends the JVM (IsolatedTestModeMain's
    // failed start calls System.exit) is kept, and the console handler Quarkus sets up during a
    // request keeps writing to the log after the request ends.
    System.setOut(runtimeLogOutput);
    System.setErr(runtimeLogErrors);
    try {
      // The object header layout the launcher starts the JVM with, as the JVM reports it.
      writer.printf("Quarkus test JVM: pid=%d startTime=%d UseCompactObjectHeaders=%s%n",
          ProcessHandle.current().pid(),
          ManagementFactory.getRuntimeMXBean().getStartTime(),
          ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
              .getVMOption("UseCompactObjectHeaders")
              .getValue());
      Map<String, String> options = parseOptions(request.getArgumentsList());
      Properties environment = new Properties();
      environment.load(new StringReader(required(options, GuestTestWorker.ACTION_ENVIRONMENT)));
      return withActionEnvironment(environment, () -> runTests(options, writer));
    } catch (Exception failure) {
      failure.printStackTrace(writer);
      return 1;
    }
  }

  private int runTests(Map<String, String> options, PrintWriter writer) throws Exception {
    Properties request = new Properties();
    try (InputStream in = Files.newInputStream(Path.of(required(options, REQUEST)))) {
      request.load(in);
    }
    String operation = required(request, "operation");
    String structure = required(request, "structure");
    Path session = Path.of(required(request, "session"));
    String selection = required(options, SELECTION);
    TestRunResultsInterface results = switch (operation) {
      case "bootstrap" -> timeRuntimePhase(
          writer,
          "test mode's start and first test run",
          () -> runtime.startSession(
              session,
              structure,
              Path.of(required(request, "application-model")),
              Path.of(required(request, "dev-mode-context")),
              selection));
      case "hot-reload" -> {
        timeRuntimePhase(writer, "the scan switching to the published generation", () -> {
          runtime.switchToPublishedGeneration();
          return null;
        });
        yield timeRuntimePhase(
            writer,
            "the test run, with the test application's augmentation and start",
            () -> runtime.runTests(selection));
      }
      default -> throw new IllegalArgumentException("Unknown test-mode session operation: " + operation);
    };
    writer.printf("Quarkus test-mode session: %s %s%n", operation, structure);
    JUnitXmlTestReport.write(results, Path.of(required(options, REPORTS_DIRECTORY)));
    return reportResults(results, writer);
  }

  /**
   * Runs one phase of a request and prints when it started and how long it took. The request's
   * output reaches the action's log only when the request ends, so each line carries its phase's
   * own UTC start time, with milliseconds as the launcher and the Quarkus log time theirs.
   */
  private static <T> T timeRuntimePhase(PrintWriter writer, String phase, Callable<T> work)
      throws Exception {
    Instant started = Instant.now();
    long startNanos = System.nanoTime();
    try {
      return work.call();
    } finally {
      writer.printf("%s Quarkus test-mode runtime: %s took %d ms%n",
          UTC_TIMESTAMP.format(started),
          phase,
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
  }

  /**
   * Prints each test case's result and output; fails for a failed test case, and for a selection
   * that reached no test class at all, as JUnit's {@code --fail-if-no-tests} does. A class skipped
   * as a whole has its tests in JUnit's test plan, and here its skipped class result.
   */
  private static int reportResults(TestRunResultsInterface results, PrintWriter writer) {
    long tests = 0;
    long failed = 0;
    for (TestClassResultInterface testClass : results.getResults().values()) {
      for (TestResultInterface result : testClass.getResults()) {
        if (!JUnitXmlTestReport.isReportedTestCase(result)) {
          continue;
        }
        tests++;
        if (result.getState() == TestResultInterface.State.FAILED) {
          failed++;
        }
        writer.printf("%s %s %s (%d ms)%n",
            result.getState(), testClass.getClassName(), result.getDisplayName(), result.getTime());
        result.getLogOutput().forEach(writer::println);
        if (!result.getProblems().isEmpty()) {
          writer.print(JUnitXmlTestReport.stackTraces(result.getProblems()));
        }
      }
    }
    writer.printf("Tests: %d, failed: %d%n", tests, failed);
    if (results.getResults().isEmpty()) {
      writer.println("ERROR: the selection reached no test class; a test application that did not"
          + " start is reported in the runtime log above");
      return 1;
    }
    return failed == 0 ? 0 : 1;
  }

  private static <T> T withActionEnvironment(Properties environment, Callable<T> action)
      throws Exception {
    var names = new TreeSet<>(System.getenv().keySet());
    names.addAll(environment.stringPropertyNames());
    if (names.isEmpty()) {
      return action.call();
    }
    String first = names.pollFirst();
    var scope = SystemLambda.withEnvironmentVariable(first, environment.getProperty(first));
    for (String name : names) {
      scope = scope.and(name, environment.getProperty(name));
    }
    return scope.execute(action);
  }

  private static Map<String, String> parseOptions(List<String> arguments) {
    if (arguments.size() % 2 != 0) {
      throw new IllegalArgumentException("Test request options must be name and value pairs");
    }
    var options = new HashMap<String, String>();
    for (int index = 0; index < arguments.size(); index += 2) {
      options.put(arguments.get(index), arguments.get(index + 1));
    }
    return options;
  }

  private static String required(Map<String, String> options, String name) {
    String value = options.get(name);
    if (value == null) {
      throw new IllegalArgumentException("Test request is missing " + name);
    }
    return value;
  }

  private static String required(Properties properties, String name) {
    String value = properties.getProperty(name);
    if (value == null) {
      throw new IllegalArgumentException("Test-mode session request is missing " + name);
    }
    return value;
  }

  @Override
  public void close() throws Exception {
    messages.close();
    runtime.close();
  }

  /** Adapts action connections to the worker API; singleplex execution stays with its handler. */
  private static final class SocketMessageProcessor implements WorkerMessageProcessor {
    private final Path endpoint;
    private final ServerSocketChannel listener;
    private final ConcurrentLinkedQueue<SocketChannel> responses = new ConcurrentLinkedQueue<>();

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
  }
}
