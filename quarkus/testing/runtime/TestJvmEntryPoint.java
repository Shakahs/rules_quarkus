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
 * as Maven Surefire runs {@code @QuarkusTest} classes, which writes their JUnit XML reports and
 * exits with their outcome.
 *
 * <p>quarkus-junit's {@code CustomLauncherInterceptor} gives the session one {@code
 * FacadeClassLoader}, which augments an application for each test profile and test resource of the
 * {@code @QuarkusTest} classes it loads, and keeps each until the session's test plan has run.
 *
 * <ul>
 *   <li>{@code run <test classes>} runs the classes.
 *   <li>{@code checkpoint <test classes>} discovers the classes, the suite's every class, so the
 *       session's {@code FacadeClassLoader} loads them and augments their applications, then
 *       checkpoints the JVM (OpenJDK CRaC, {@code -XX:CRaCCheckpointTo}), which then exits. A test
 *       action restores it ({@code -XX:CRaCRestoreFrom}): the checkpoint returns, and the session
 *       runs the action's classes, {@value #SELECTION_VARIABLE}, in the applications it augmented.
 * </ul>
 *
 * <p>The action's classes, where their reports go and how the run stops are the environment
 * variables {@value #SELECTION_VARIABLE}, {@value #REPORTS_VARIABLE}, {@value #FAIL_FAST_VARIABLE}
 * and {@value #FAIL_IF_NO_TESTS_VARIABLE}: a restored JVM has the restoring action's environment,
 * which the JDK makes its own on restore.
 */
public final class TestJvmEntryPoint {
  /** The test classes a restored JVM runs, comma-separated. */
  static final String SELECTION_VARIABLE = "QUARKUS_TEST_SELECTION";

  /** The directory the classes' JUnit XML reports are written into. */
  static final String REPORTS_VARIABLE = "QUARKUS_TEST_REPORTS_DIR";

  /** {@code true} to stop the run at its first failed test, as JUnit's {@code --fail-fast}. */
  static final String FAIL_FAST_VARIABLE = "QUARKUS_TEST_FAIL_FAST";

  /** {@code true} to fail a run that found no test, as JUnit's {@code --fail-if-no-tests}. */
  static final String FAIL_IF_NO_TESTS_VARIABLE = "QUARKUS_TEST_FAIL_IF_NO_TESTS";

  private static final int REPORTED_STACK_TRACE_LINES = 100;

  private static final DateTimeFormatter UTC_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private static final PrintStream LOG = System.out;

  private TestJvmEntryPoint() {}

  public static void main(String[] arguments) throws Exception {
    if (arguments.length != 2) {
      throw new IllegalArgumentException("Expected: run|checkpoint <test classes>");
    }
    List<String> testClasses = splitTestClasses(arguments[1]);
    LauncherSession session = LauncherFactory.openSession();
    Launcher launcher = session.getLauncher();
    List<String> selectedClasses =
        switch (arguments[0]) {
          case "run" -> testClasses;
          case "checkpoint" -> {
            timePhase(
                "loading the suite's test classes and augmenting their applications",
                () -> launcher.discover(discoveryRequest(testClasses)));
            logEvent("checkpointing the test JVM");
            org.crac.Core.checkpointRestore();
            logEvent("restored the test JVM");
            yield splitTestClasses(requiredVariable(SELECTION_VARIABLE));
          }
          default -> throw new IllegalArgumentException("Unknown command: " + arguments[0]);
        };
    TestExecutionSummary summary = timePhase("the test run", () -> runTests(launcher, selectedClasses));
    // Quarkus, Vert.x and Testcontainers leave non-daemon threads.
    System.exit(reportSummary(summary));
  }

  /** Runs the classes with JUnit's XML reports, stopping at the first failure when asked to. */
  private static TestExecutionSummary runTests(Launcher launcher, List<String> testClasses) {
    var out = new PrintWriter(LOG, true, StandardCharsets.UTF_8);
    var summary = new SummaryGeneratingListener();
    var request =
        LauncherExecutionRequestBuilder.request(discoveryRequest(testClasses))
            .listeners(
                summary,
                new LegacyXmlReportGeneratingListener(
                    Path.of(requiredVariable(REPORTS_VARIABLE)), out));
    if (Boolean.parseBoolean(requiredVariable(FAIL_FAST_VARIABLE))) {
      CancellationToken cancellation = CancellationToken.create();
      request.cancellationToken(cancellation).listeners(new FirstFailureCancellation(cancellation));
    }
    launcher.execute(request.build());
    return summary.getSummary();
  }

  private static LauncherDiscoveryRequest discoveryRequest(List<String> testClasses) {
    return LauncherDiscoveryRequestBuilder.request()
        .selectors(testClasses.stream().map(testClass -> selectClass(testClass)).toList())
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
    if (summary.getTestsFoundCount() == 0
        && Boolean.parseBoolean(requiredVariable(FAIL_IF_NO_TESTS_VARIABLE))) {
      LOG.println("ERROR: the selection found no test");
      return 1;
    }
    return 0;
  }

  /** Cancels the run at its first failed test or container, as JUnit's {@code --fail-fast}. */
  private record FirstFailureCancellation(CancellationToken cancellation)
      implements TestExecutionListener {
    @Override
    public void executionFinished(TestIdentifier testIdentifier, TestExecutionResult result) {
      if (result.getStatus() == FAILED) {
        cancellation.cancel();
      }
    }
  }

  private static List<String> splitTestClasses(String testClasses) {
    return Arrays.stream(testClasses.split(",")).filter(testClass -> !testClass.isEmpty()).toList();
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

  private static void logEvent(String event) {
    LOG.printf(
        "%s Quarkus test JVM: %s (pid %d)%n",
        UTC_TIMESTAMP.format(Instant.now()), event, ProcessHandle.current().pid());
  }

  private static String requiredVariable(String name) {
    String value = System.getenv(name);
    if (value == null) {
      throw new IllegalArgumentException("The test JVM's environment is missing " + name);
    }
    return value;
  }
}
