package com.clementguillot.quarkifier.testing.runtime;

import io.quarkus.bootstrap.BootstrapConstants;
import io.quarkus.bootstrap.classloading.QuarkusClassLoader;
import io.quarkus.deployment.dev.DevModeContext;
import io.quarkus.deployment.dev.DevModeMain;
import io.quarkus.dev.testing.results.TestRunResultsInterface;
import java.io.ObjectInputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Upstream's Quarkus test mode ({@code quarkus:test}) in the test JVM: continuous testing, which
 * runs tests on demand and is otherwise idle.
 *
 * <p>{@link DevModeMain} starts {@code IsolatedTestModeMain} in the augmentation class loader of
 * the session's {@code CuratedApplication}, exactly as Maven's {@code quarkus:test} does. Test
 * mode's {@code TestHandler} starts continuous testing, whose first run runs the selection {@code
 * quarkus:test -Dtest} names through {@code quarkus-internal.test.specific-selection}. Later runs
 * are {@code TestSupport.runSpecificTestSynchronously}, the entry point Quarkus's own Dev UI and Dev
 * MCP use for one-shot test runs. Results come back through the development-mode SPI's
 * cross-class-loader interfaces.
 */
final class QuarkusTestModeRuntime {

  /**
   * The system property naming the session directory to the session's {@code GenerationSwitch}
   * ({@code GenerationSwitch.SESSION_PROPERTY}).
   */
  private static final String SESSION_PROPERTY = "rules_quarkus.dev.session";

  /** The selection {@code quarkus:test -Dtest} passes to test mode's first run (DevMojo). */
  private static final String SPECIFIC_SELECTION_PROPERTY =
      "quarkus-internal.test.specific-selection";

  private static final String TEST_SUPPORT = "io.quarkus.deployment.dev.testing.TestSupport";

  private Thread testModeThread;
  private volatile Throwable testModeFailure;
  private ClassLoader augmentationClassLoader;

  /**
   * Starts test mode for {@code session}, with {@code firstRunSelection} as its first run's tests,
   * and returns that run's results once it has completed.
   *
   * @param session the session directory
   * @param applicationModel the session's serialized application model
   * @param contextFile the session's serialized test-mode context
   * @param firstRunSelection test classes, comma-separated, as Quarkus's test selection takes them
   * @throws Exception if test mode does not start or stops during its first run
   */
  TestRunResultsInterface start(
      Path session, Path applicationModel, Path contextFile, String firstRunSelection)
      throws Exception {
    DevModeContext context;
    try (var in = new ObjectInputStream(Files.newInputStream(contextFile))) {
      context = (DevModeContext) in.readObject();
    }
    // Quarkus reads the model from these properties when it bootstraps (BootstrapAppModelFactory);
    // test mode bootstraps the test model as its application model.
    System.setProperty(BootstrapConstants.SERIALIZED_APP_MODEL, applicationModel.toString());
    System.setProperty(BootstrapConstants.SERIALIZED_TEST_APP_MODEL, applicationModel.toString());
    System.setProperty(SESSION_PROPERTY, session.toString());
    // The prefix runSpecificTestSynchronously gives a project without Gradle build files.
    System.setProperty(SPECIFIC_SELECTION_PROPERTY, "maven:" + firstRunSelection);
    DevModeMain testMode = new DevModeMain(context);
    testModeThread =
        new Thread(
            () -> {
              try {
                testMode.start();
              } catch (Throwable failure) {
                testModeFailure = failure;
              }
            },
            "quarkus-test-mode");
    testModeThread.setDaemon(true);
    testModeThread.start();
    augmentationClassLoader = awaitTestSupport();
    return awaitFirstTestRun();
  }

  /**
   * Pauses continuous testing, as the test console's pause key does: test mode then runs tests only
   * when asked to ({@link #runTests}), and is otherwise idle.
   */
  void pauseContinuousTesting() throws Exception {
    invoke(testSupportClass().getMethod("stop"), testSupport());
  }

  /**
   * Runs the selected tests and returns their results.
   *
   * @param selection test classes, comma-separated, as Quarkus's test selection takes them
   */
  TestRunResultsInterface runTests(String selection) throws Exception {
    return (TestRunResultsInterface)
        invoke(
            testSupportClass().getMethod("runSpecificTestSynchronously", String.class),
            testSupport(),
            selection);
  }

  /**
   * The results of the first run of test mode's continuous testing, once it has completed: the run
   * records its results before it clears its running state.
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
