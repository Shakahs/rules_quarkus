package com.clementguillot.quarkifier.testing.runtime;

import io.quarkus.dev.testing.results.TestClassResultInterface;
import io.quarkus.dev.testing.results.TestResultInterface;
import io.quarkus.dev.testing.results.TestRunResultsInterface;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/**
 * The test JVM's entry point: Quarkus test mode ({@link QuarkusTestModeRuntime}) running a test
 * action's test classes, which writes their JUnit reports and exits with their outcome.
 *
 * <ul>
 *   <li>{@code run <session request>} starts test mode with the action's classes as its first run.
 *   <li>{@code checkpoint <session request>} starts test mode with a first run of no test class,
 *       pauses continuous testing, and checkpoints the idle JVM (OpenJDK CRaC, {@code
 *       -XX:CRaCCheckpointTo}), which then exits. A test action restores it ({@code
 *       -XX:CRaCRestoreFrom}): the checkpoint returns, and test mode runs the action's classes on
 *       demand.
 * </ul>
 *
 * <p>The session request is what the Quarkifier's {@code test-runtime} step prepared. The action's
 * classes and where their reports go are the environment variables {@value #SELECTION_VARIABLE}
 * and {@value #REPORTS_VARIABLE}: a restored JVM has the restoring action's environment, which the
 * JDK makes its own on restore.
 */
public final class TestModeRuntimeMain {
  /** The test classes to run, comma-separated, as Quarkus's test selection takes them. */
  static final String SELECTION_VARIABLE = "QUARKUS_TEST_SELECTION";

  /** The directory the classes' JUnit XML reports are written into. */
  static final String REPORTS_VARIABLE = "QUARKUS_TEST_REPORTS_DIR";

  /**
   * A first run's selection that names no test class: the checkpoint's test mode starts without
   * running a test.
   */
  private static final String NO_TEST_CLASS = TestModeRuntimeMain.class.getName() + "$NoTestClass";

  private static final DateTimeFormatter UTC_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private static final PrintStream LOG = System.out;

  private TestModeRuntimeMain() {}

  public static void main(String[] arguments) throws Exception {
    if (arguments.length != 2) {
      throw new IllegalArgumentException("Expected: run|checkpoint <session request>");
    }
    Properties sessionRequest = new Properties();
    try (InputStream in = Files.newInputStream(Path.of(arguments[1]))) {
      sessionRequest.load(in);
    }
    Path session = Path.of(required(sessionRequest, "session"));
    Path applicationModel = Path.of(required(sessionRequest, "application-model"));
    Path context = Path.of(required(sessionRequest, "dev-mode-context"));
    var runtime = new QuarkusTestModeRuntime();
    TestRunResultsInterface results =
        switch (arguments[0]) {
          case "run" -> timePhase("test mode's start and test run",
              () -> runtime.start(session, applicationModel, context, requiredVariable(SELECTION_VARIABLE)));
          case "checkpoint" -> {
            timePhase("test mode's start", () -> runtime.start(session, applicationModel, context, NO_TEST_CLASS));
            runtime.pauseContinuousTesting();
            logEvent("checkpointing the idle test JVM");
            org.crac.Core.checkpointRestore();
            logEvent("restored the idle test JVM");
            yield timePhase("the test run", () -> runtime.runTests(requiredVariable(SELECTION_VARIABLE)));
          }
          default -> throw new IllegalArgumentException("Unknown command: " + arguments[0]);
        };
    JUnitXmlTestReport.write(results, Path.of(requiredVariable(REPORTS_VARIABLE)));
    // Quarkus, Vert.x and Testcontainers leave non-daemon threads.
    System.exit(printResults(results));
  }

  /** Runs one phase and logs when it started and how long it took. */
  private static <T> T timePhase(String phase, Callable<T> work) throws Exception {
    Instant started = Instant.now();
    long startNanos = System.nanoTime();
    try {
      return work.call();
    } finally {
      LOG.printf("%s Quarkus test mode: %s took %d ms%n",
          UTC_TIMESTAMP.format(started), phase,
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }
  }

  private static void logEvent(String event) {
    LOG.printf("%s Quarkus test mode: %s (pid %d)%n",
        UTC_TIMESTAMP.format(Instant.now()), event, ProcessHandle.current().pid());
  }

  /**
   * Prints each test case's result and output; fails for a failed test case, and for a selection
   * that reached no test class at all, as JUnit's {@code --fail-if-no-tests} does. A class skipped
   * as a whole has its skipped class result.
   */
  private static int printResults(TestRunResultsInterface results) {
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
        LOG.printf("%s %s %s (%d ms)%n",
            result.getState(), testClass.getClassName(), result.getDisplayName(), result.getTime());
        result.getLogOutput().forEach(LOG::println);
        if (!result.getProblems().isEmpty()) {
          LOG.print(JUnitXmlTestReport.stackTraces(result.getProblems()));
        }
      }
    }
    LOG.printf("Tests: %d, failed: %d%n", tests, failed);
    if (results.getResults().isEmpty()) {
      LOG.println("ERROR: the selection reached no test class; a test application that did not"
          + " start is reported in the log above");
      return 1;
    }
    return failed == 0 ? 0 : 1;
  }

  private static String required(Properties properties, String name) {
    String value = properties.getProperty(name);
    if (value == null) {
      throw new IllegalArgumentException("The test-mode session request is missing " + name);
    }
    return value;
  }

  private static String requiredVariable(String name) {
    String value = System.getenv(name);
    if (value == null) {
      throw new IllegalArgumentException("The test JVM's environment is missing " + name);
    }
    return value;
  }
}
