package com.clementguillot.quarkifier.testing.runtime;

import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import io.quarkus.bootstrap.BootstrapConstants;
import io.quarkus.bootstrap.classloading.QuarkusClassLoader;
import io.quarkus.deployment.dev.DevModeContext;
import io.quarkus.deployment.dev.DevModeMain;
import io.quarkus.dev.testing.results.TestRunResultsInterface;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Upstream's Quarkus test mode ({@code quarkus:test}) running in the guest's resident JVM.
 *
 * <p>{@link DevModeMain} starts {@code IsolatedTestModeMain} in the augmentation class loader of
 * the session's {@code CuratedApplication}, exactly as Maven's {@code quarkus:test} does. Tests run
 * through that runtime's {@code TestSupport.runSpecificTestSynchronously}, the entry point Quarkus's
 * own Dev UI and Dev MCP use for one-shot test runs, and their results come back through the
 * development-mode SPI's cross-class-loader interfaces.
 *
 * <p>An action of the running session's structure has published its classes as the session's next
 * generation; {@link #switchToPublishedGeneration} runs Quarkus's scan, inside which the session's
 * {@code GenerationSwitch} moves the session to it, as dev mode's hot reload does. An action of
 * another structure starts a new session: {@link #startSession} closes the running one and starts
 * test mode again in this JVM. Dev Services survive that through Quarkus's {@code
 * RunningDevServicesRegistry}, which lives in the system class loader.
 */
final class QuarkusTestModeRuntime implements AutoCloseable {

  /**
   * The system property naming the session directory to the session's {@code GenerationSwitch}
   * ({@code GenerationSwitch.SESSION_PROPERTY}).
   */
  private static final String SESSION_PROPERTY = "rules_quarkus.dev.session";

  /** The selection {@code quarkus:test -Dtest} passes to test mode's first run (DevMojo). */
  private static final String SPECIFIC_SELECTION_PROPERTY =
      "quarkus-internal.test.specific-selection";

  private static final String TEST_SUPPORT = "io.quarkus.deployment.dev.testing.TestSupport";
  private static final String RUNTIME_UPDATES_PROCESSOR =
      "io.quarkus.deployment.dev.RuntimeUpdatesProcessor";
  private static final String ACTIVE_STRUCTURE = "active-structure";
  private static final String SESSIONS = "sessions";
  private static final long SHUTDOWN_SECONDS = 60;

  private final Path runtimeDirectory;
  private DevModeMain testMode;
  private Thread testModeThread;
  private volatile Throwable testModeFailure;
  private ClassLoader augmentationClassLoader;
  private Path session;

  QuarkusTestModeRuntime(Path runtimeDirectory) {
    this.runtimeDirectory = runtimeDirectory;
  }

  /**
   * Closes the running session, if any, starts test mode for {@code newSession} with {@code
   * selection} as its tests, and returns the results of test mode's first run.
   *
   * <p>Test mode's {@code TestHandler} always starts continuous testing, whose first run runs the
   * selection {@code quarkus:test -Dtest} names through {@code quarkus-internal.test.specific-
   * selection}; that run is this request's. Continuous testing is then paused, as the test
   * console's pause key does, so later requests' generation switches start no background run:
   * those requests run their tests through {@link #runTests}.
   *
   * @param newSession the session directory
   * @param structure the session's structure identity
   * @param applicationModel the session's serialized application model
   * @param contextFile the session's serialized test-mode context
   * @param selection test classes, comma-separated, as Quarkus's test selection takes them
   * @throws Exception if test mode does not start
   */
  TestRunResultsInterface startSession(
      Path newSession, String structure, Path applicationModel, Path contextFile, String selection)
      throws Exception {
    close();
    DevModeContext context;
    try (var in = new ObjectInputStream(Files.newInputStream(contextFile))) {
      context = (DevModeContext) in.readObject();
    }
    // Quarkus reads the model from these properties when it bootstraps (BootstrapAppModelFactory);
    // test mode bootstraps the test model as its application model.
    System.setProperty(BootstrapConstants.SERIALIZED_APP_MODEL, applicationModel.toString());
    System.setProperty(BootstrapConstants.SERIALIZED_TEST_APP_MODEL, applicationModel.toString());
    System.setProperty(SESSION_PROPERTY, newSession.toString());
    // The prefix runSpecificTestSynchronously gives a project without Gradle build files.
    System.setProperty(SPECIFIC_SELECTION_PROPERTY, "maven:" + selection);
    testModeFailure = null;
    testMode = new DevModeMain(context);
    DevModeMain starting = testMode;
    testModeThread =
        new Thread(
            () -> {
              try {
                starting.start();
              } catch (Throwable failure) {
                testModeFailure = failure;
              }
            },
            "quarkus-test-mode");
    testModeThread.setDaemon(true);
    testModeThread.start();
    augmentationClassLoader = awaitTestSupport();
    TestRunResultsInterface firstRun = awaitFirstTestRun();
    invoke(testSupportClass().getMethod("stop"), testSupport());
    session = newSession;
    Files.writeString(runtimeDirectory.resolve(ACTIVE_STRUCTURE), structure + "\n");
    deleteOtherSessions(newSession);
    return firstRun;
  }

  /**
   * Runs Quarkus's scan, inside which the session's {@code GenerationSwitch} moves the session to
   * its newest published generation.
   *
   * @throws IOException if the session did not move to its published generation
   */
  void switchToPublishedGeneration() throws Exception {
    requireSession();
    Class<?> processorClass = augmentationClassLoader.loadClass(RUNTIME_UPDATES_PROCESSOR);
    Object processor = processorClass.getField("INSTANCE").get(null);
    invoke(processorClass.getMethod("doScan", boolean.class), processor, false);
    Path ready = Files.readSymbolicLink(session.resolve("ready"));
    Path current = Files.readSymbolicLink(session.resolve("current"));
    if (!ready.equals(current)) {
      throw new IOException(
          "Quarkus's scan left session " + session + " at " + current + ", not " + ready
              + "; live reload must be enabled for the test-mode runtime");
    }
  }

  /**
   * Runs the selected tests and returns their results.
   *
   * @param selection test classes, comma-separated, as Quarkus's test selection takes them
   */
  TestRunResultsInterface runTests(String selection) throws Exception {
    requireSession();
    return (TestRunResultsInterface)
        invoke(
            testSupportClass().getMethod("runSpecificTestSynchronously", String.class),
            testSupport(),
            selection);
  }

  /** Closes the running session's test mode, keeping this JVM and its Dev Services. */
  @Override
  public void close() throws Exception {
    if (testMode == null) {
      return;
    }
    // IsolatedTestModeMain waits for Quarkus to exit before its entry point returns.
    if (augmentationClassLoader != null) {
      invoke(augmentationClassLoader.loadClass("io.quarkus.runtime.Quarkus").getMethod("asyncExit"), null);
    }
    testModeThread.join(TimeUnit.SECONDS.toMillis(SHUTDOWN_SECONDS));
    testMode.close();
    Files.deleteIfExists(runtimeDirectory.resolve(ACTIVE_STRUCTURE));
    testMode = null;
    testModeThread = null;
    augmentationClassLoader = null;
    session = null;
  }

  /**
   * The results of the first run of the starting session's continuous testing, once it has
   * completed: the run records its results before it clears its running state.
   */
  private TestRunResultsInterface awaitFirstTestRun() throws Exception {
    Class<?> testSupportClass = testSupportClass();
    Object testSupport = testSupport();
    while (true) {
      Object results = invoke(testSupportClass.getMethod("getResults"), testSupport);
      long running = (Long) invoke(testSupportClass.getMethod("getRunningTestRunId"), testSupport);
      if (results != null && running == -1) {
        return (TestRunResultsInterface) results;
      }
      if (testModeFailure != null || !testModeThread.isAlive()) {
        throw new IllegalStateException("Quarkus test mode stopped during its first test run",
            testModeFailure);
      }
      Thread.sleep(100);
    }
  }

  private Class<?> testSupportClass() throws ClassNotFoundException {
    return augmentationClassLoader.loadClass(TEST_SUPPORT);
  }

  private Object testSupport() throws Exception {
    return ((Optional<?>) invoke(testSupportClass().getMethod("instance"), null))
        .orElseThrow(() -> new IllegalStateException("Quarkus test mode has no TestSupport"));
  }

  /**
   * The augmentation class loader of the starting session, once test mode's {@code TestHandler}
   * has started its {@code TestSupport}: {@code CuratedApplication.runInAugmentClassLoader} runs
   * test mode with it as the context class loader.
   */
  private ClassLoader awaitTestSupport() throws Exception {
    ClassLoader augmentation = null;
    while (true) {
      if (testModeFailure != null) {
        throw new IllegalStateException("Quarkus test mode failed to start", testModeFailure);
      }
      if (augmentation == null
          && testModeThread.getContextClassLoader() instanceof QuarkusClassLoader loader) {
        augmentation = loader;
      }
      if (augmentation != null) {
        Class<?> testSupportClass = augmentation.loadClass(TEST_SUPPORT);
        Optional<?> testSupport = (Optional<?>) invoke(testSupportClass.getMethod("instance"), null);
        if (testSupport.isPresent()
            && (Boolean) invoke(testSupportClass.getMethod("isStarted"), testSupport.get())) {
          return augmentation;
        }
      } else if (!testModeThread.isAlive()) {
        throw new IllegalStateException("Quarkus test mode stopped before it started");
      }
      Thread.sleep(100);
    }
  }

  private void requireSession() {
    if (session == null) {
      throw new IllegalStateException("The test-mode runtime has no session");
    }
  }

  /** Deletes every session but {@code keep}, all of them together. */
  private void deleteOtherSessions(Path keep) throws IOException {
    Path sessions = runtimeDirectory.resolve(SESSIONS);
    List<Path> otherSessions;
    try (Stream<Path> entries = Files.list(sessions)) {
      otherSessions = entries.filter(entry -> !entry.equals(keep)).toList();
    }
    VirtualThreadFileOperations.deleteTrees(otherSessions);
  }

  private static Object invoke(java.lang.reflect.Method method, Object target, Object... arguments)
      throws Exception {
    try {
      return method.invoke(target, arguments);
    } catch (InvocationTargetException failure) {
      if (failure.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw failure;
    }
  }
}
