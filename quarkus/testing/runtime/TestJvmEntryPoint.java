package com.clementguillot.quarkifier.testing.runtime;

import static org.junit.platform.engine.TestExecutionResult.Status.FAILED;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import org.junit.platform.engine.CancellationToken;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherExecutionRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.platform.launcher.listeners.TestExecutionSummary;
import org.junit.platform.reporting.legacy.xml.LegacyXmlReportGeneratingListener;

/**
 * The test JVM's entry point: one JUnit Platform launcher session running a test action's classes,
 * as Maven Surefire runs {@code @QuarkusTest} classes, which writes their JUnit XML reports,
 * closes, and exits with their outcome.
 *
 * <ul>
 *   <li>{@code run <test classes>} runs the classes.
 *   <li>{@code checkpoint <warm-up class> <test classes>} runs the suite's classes in one execution,
 *       the warm-up class first. Once the warm-up class has run, its application started and the
 *       JVM warm, the JVM checkpoints (OpenJDK CRaC, {@code -XX:CRaCCheckpointTo}) and then exits
 *       ({@link WarmUpCheckpointCondition}). A test action restores it ({@code
 *       -XX:CRaCRestoreFrom}): the execution goes on with the action's classes, {@value
 *       TestJvmCheckpoint#SELECTION_VARIABLE}, and skips the others.
 * </ul>
 *
 * <p>Where the classes' reports go and how the run stops are the environment variables {@value
 * #REPORTS_VARIABLE}, {@value #FAIL_FAST_VARIABLE} and {@value #FAIL_IF_NO_TESTS_VARIABLE}: a
 * restored JVM has the restoring action's environment, which the JDK makes its own on restore.
 */
public final class TestJvmEntryPoint {
  /** The directory the classes' JUnit XML reports are written into. */
  static final String REPORTS_VARIABLE = "QUARKUS_TEST_REPORTS_DIR";

  /** {@code true} to stop the run at its first failed test, as JUnit's {@code --fail-fast}. */
  static final String FAIL_FAST_VARIABLE = "QUARKUS_TEST_FAIL_FAST";

  /** {@code true} to fail a run that ran no test, as JUnit's {@code --fail-if-no-tests}. */
  static final String FAIL_IF_NO_TESTS_VARIABLE = "QUARKUS_TEST_FAIL_IF_NO_TESTS";

  private static final int REPORTED_STACK_TRACE_LINES = 100;

  private static final DateTimeFormatter UTC_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private static final PrintStream LOG = System.out;

  private TestJvmEntryPoint() {}

  public static void main(String[] arguments) throws Exception {
    DevServiceRestoreReadiness.registerReadinessHook();
    int exitStatus;
    // Closing the session tells its listeners the run finished before the JVM exits.
    try (LauncherSession session = LauncherFactory.openSession()) {
      exitStatus = runTestClasses(session.getLauncher(), arguments);
    }
    // Quarkus, Vert.x and Testcontainers leave non-daemon threads.
    System.exit(exitStatus);
  }

  /** Runs the classes the arguments name and returns the JVM's exit status. */
  private static int runTestClasses(Launcher launcher, String[] arguments) throws Exception {
    var summary = new SummaryGeneratingListener();
    switch (arguments.length > 0 ? arguments[0] : "") {
      case "run" -> {
        requireArguments(arguments, 2, "run <test classes>");
        List<String> testClasses = TestJvmCheckpoint.splitTestClasses(arguments[1]);
        timePhase(
            "the test run",
            () -> {
              launcher.execute(
                  executionRequest(discoveryRequest(testClasses, Map.of()), testRunListeners(summary))
                      .build());
              return null;
            });
      }
      case "checkpoint" -> {
        requireArguments(arguments, 3, "checkpoint <warm-up class> <test classes>");
        String warmUpClass = arguments[1];
        List<String> testClasses = TestJvmCheckpoint.splitTestClasses(arguments[2]);
        timePhase(
            "the warm-up class, the checkpoint and the restored test run",
            () -> {
              launcher.execute(
                  executionRequest(
                          discoveryRequest(testClasses, warmUpCheckpointConfiguration(warmUpClass)),
                          List.of(new RestoredRunListener(testRunListeners(summary), warmUpClass)))
                      .build());
              return null;
            });
        if (TestJvmCheckpoint.checkpointFailure() != null) {
          LOG.println(
              "ERROR: the test JVM did not checkpoint after its warm-up class " + warmUpClass);
          TestJvmCheckpoint.checkpointFailure().printStackTrace(LOG);
          return 1;
        }
        if (!TestJvmCheckpoint.isRestored()) {
          LOG.println(
              "ERROR: the test JVM never checkpointed: the suite has no class to run after its"
                  + " warm-up class "
                  + warmUpClass);
          return 1;
        }
      }
      default ->
          throw new IllegalArgumentException(
              "Expected: run <test classes> | checkpoint <warm-up class> <test classes>");
    }
    return reportSummary(summary.getSummary());
  }

  /**
   * JUnit Jupiter's configuration of the test checkpoint's execution: the warm-up class, which
   * {@link WarmUpClassOrderer} orders first (the launcher makes it quarkus-junit's secondary
   * orderer), and the checkpoint after it ({@link WarmUpCheckpointCondition}).
   */
  private static Map<String, String> warmUpCheckpointConfiguration(String warmUpClass) {
    return Map.of(
        TestJvmCheckpoint.WARM_UP_CLASS_PARAMETER,
        warmUpClass,
        "junit.jupiter.extensions.autodetection.enabled",
        "true",
        "junit.jupiter.extensions.autodetection.include",
        WarmUpCheckpointCondition.class.getName());
  }

  /**
   * The test run's listeners: its summary, JUnit's XML reports, and, when the action asks for it,
   * the run's stop at its first failure.
   */
  private static List<TestExecutionListener> testRunListeners(SummaryGeneratingListener summary) {
    var out = new PrintWriter(LOG, true, StandardCharsets.UTF_8);
    return List.of(
        summary,
        new LegacyXmlReportGeneratingListener(Path.of(requiredVariable(REPORTS_VARIABLE)), out),
        new FirstFailureCancellation(TEST_RUN_CANCELLATION));
  }

  /** Cancels the run when {@link FirstFailureCancellation} sees its first failure. */
  private static final CancellationToken TEST_RUN_CANCELLATION = CancellationToken.create();

  private static LauncherExecutionRequestBuilder executionRequest(
      LauncherDiscoveryRequest discoveryRequest, List<TestExecutionListener> listeners) {
    return LauncherExecutionRequestBuilder.request(discoveryRequest)
        .listeners(listeners.toArray(TestExecutionListener[]::new))
        .cancellationToken(TEST_RUN_CANCELLATION);
  }

  private static LauncherDiscoveryRequest discoveryRequest(
      List<String> testClasses, Map<String, String> configuration) {
    return LauncherDiscoveryRequestBuilder.request()
        .selectors(testClasses.stream().map(testClass -> selectClass(testClass)).toList())
        .configurationParameters(configuration)
        .build();
  }

  /** Prints the summary and its failures; fails for a failure or, when asked to, for no test. */
  private static int reportSummary(TestExecutionSummary summary) {
    var out = new PrintWriter(LOG, true, StandardCharsets.UTF_8);
    summary.printTo(out);
    summary.printFailuresTo(out, REPORTED_STACK_TRACE_LINES);
    if (summary.getTotalFailureCount() > 0) {
      return 1;
    }
    if (summary.getTestsStartedCount() == 0
        && Boolean.parseBoolean(requiredVariable(FAIL_IF_NO_TESTS_VARIABLE))) {
      LOG.println("ERROR: the selection ran no test");
      return 1;
    }
    return 0;
  }

  /**
   * Cancels the run at its first failed test or container, as JUnit's {@code --fail-fast}, when
   * the action asks for it: {@value #FAIL_FAST_VARIABLE} is read when the failure happens, so a
   * restored JVM reads the restoring action's.
   */
  private record FirstFailureCancellation(CancellationToken cancellation)
      implements TestExecutionListener {
    @Override
    public void executionFinished(TestIdentifier testIdentifier, TestExecutionResult result) {
      if (result.getStatus() == FAILED
          && Boolean.parseBoolean(requiredVariable(FAIL_FAST_VARIABLE))) {
        cancellation.cancel();
      }
    }
  }

  private static void requireArguments(String[] arguments, int count, String usage) {
    if (arguments.length != count) {
      throw new IllegalArgumentException("Expected: " + usage);
    }
  }

  /** Runs one phase and logs when it started and how long it took. */
  private static <T> T timePhase(String phase, Callable<T> work) throws Exception {
    Instant started = Instant.now();
    long startNanos = System.nanoTime();
    try {
      return work.call();
    } finally {
      LOG.printf(
          "%s Quarkus test JVM: %s took %d ms%n",
          UTC_TIMESTAMP.format(started),
          phase,
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
  }

  private static String requiredVariable(String name) {
    String value = System.getenv(name);
    if (value == null) {
      throw new IllegalArgumentException("The test JVM's environment is missing " + name);
    }
    return value;
  }
}
