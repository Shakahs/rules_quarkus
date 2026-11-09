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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.platform.engine.CancellationToken;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.launcher.Launcher;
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
 * closes, and exits with their outcome. Its one argument is the comma-separated test classes.
 *
 * <p>Where the classes' reports go and how the run stops are the environment variables {@value
 * #REPORTS_VARIABLE}, {@value #FAIL_FAST_VARIABLE} and {@value #FAIL_IF_NO_TESTS_VARIABLE}.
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

  /** Cancels the run when {@link FirstFailureCancellation} sees its first failure. */
  private static final CancellationToken TEST_RUN_CANCELLATION = CancellationToken.create();

  private TestJvmEntryPoint() {}

  public static void main(String[] arguments) {
    if (arguments.length != 1) {
      throw new IllegalArgumentException("Expected: <test classes>");
    }
    List<String> testClasses =
        Arrays.stream(arguments[0].split(",")).filter(testClass -> !testClass.isEmpty()).toList();
    int exitStatus;
    // Closing the session tells its listeners the run finished before the JVM exits.
    try (LauncherSession session = LauncherFactory.openSession()) {
      exitStatus = runTestClasses(session.getLauncher(), testClasses);
    }
    // Quarkus, Vert.x and Testcontainers leave non-daemon threads.
    System.exit(exitStatus);
  }

  /** Runs the classes and returns the JVM's exit status. */
  private static int runTestClasses(Launcher launcher, List<String> testClasses) {
    var summary = new SummaryGeneratingListener();
    var out = new PrintWriter(LOG, true, StandardCharsets.UTF_8);
    var discoveryRequest =
        LauncherDiscoveryRequestBuilder.request()
            .selectors(testClasses.stream().map(testClass -> selectClass(testClass)).toList())
            .build();
    Instant started = Instant.now();
    long startNanos = System.nanoTime();
    try {
      launcher.execute(
          LauncherExecutionRequestBuilder.request(discoveryRequest)
              .listeners(
                  summary,
                  new LegacyXmlReportGeneratingListener(
                      Path.of(requiredVariable(REPORTS_VARIABLE)), out),
                  new FirstFailureCancellation(TEST_RUN_CANCELLATION))
              .cancellationToken(TEST_RUN_CANCELLATION)
              .build());
    } finally {
      LOG.printf(
          "%s Quarkus test JVM: the test run took %d ms%n",
          UTC_TIMESTAMP.format(started),
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
    return reportSummary(summary.getSummary(), out);
  }

  /** Prints the summary and its failures; fails for a failure or, when asked to, for no test. */
  private static int reportSummary(TestExecutionSummary summary, PrintWriter out) {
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
   * the action asks for it ({@value #FAIL_FAST_VARIABLE}).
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

  private static String requiredVariable(String name) {
    String value = System.getenv(name);
    if (value == null) {
      throw new IllegalArgumentException("The test JVM's environment is missing " + name);
    }
    return value;
  }
}
