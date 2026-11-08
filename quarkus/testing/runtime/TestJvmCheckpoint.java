package com.clementguillot.quarkifier.testing.runtime;

import com.sun.management.HotSpotDiagnosticMXBean;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import javax.management.JMException;
import javax.management.ObjectName;
import org.junit.platform.engine.TestExecutionResult;

/**
 * The test JVM's checkpoint, taken inside the suite's one JUnit execution once its warm-up class
 * has run: the warm-up class's application is started and the JVM warm, and the execution goes
 * on after the restore with the restoring action's classes, {@value #SELECTION_VARIABLE}.
 */
final class TestJvmCheckpoint {
  /** The test classes a restored JVM runs, comma-separated. */
  static final String SELECTION_VARIABLE = "QUARKUS_TEST_SELECTION";

  /** The configuration parameter naming the class the JVM runs before it checkpoints. */
  static final String WARM_UP_CLASS_PARAMETER = "rules_quarkus.test.warm-up-class";

  private static final DateTimeFormatter UTC_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  /** The restoring action's classes; {@code null} until the JVM is restored. */
  private static volatile Set<String> restoredSelection;

  /** Why the JVM could not checkpoint; {@code null} unless it tried and failed. */
  private static volatile Exception checkpointFailure;

  /** The warm-up class's first test or container that did not succeed; {@code null} while none. */
  private static volatile Exception warmUpFailure;

  private TestJvmCheckpoint() {}

  /**
   * Records a test or container of the warm-up class that did not succeed: the JVM then never
   * checkpoints, as its application is not in the state the restoring actions' classes expect.
   */
  static synchronized void recordWarmUpFailure(String uniqueId, TestExecutionResult result) {
    if (warmUpFailure == null) {
      warmUpFailure =
          new IllegalStateException(
              "The warm-up class's " + uniqueId + " finished " + result.getStatus(),
              result.getThrowable().orElse(null));
    }
  }

  /**
   * Checkpoints the JVM, once, if the warm-up class succeeded; returns in the restored JVM, with the
   * restoring action's selection. A failed warm-up class or checkpoint is printed and recorded
   * ({@link #checkpointFailure()}), and the checkpoint is not tried again.
   */
  static synchronized void checkpointAndRestore() {
    if (restoredSelection != null || checkpointFailure != null) {
      return;
    }
    if (warmUpFailure != null) {
      checkpointFailure = warmUpFailure;
      logEvent("the warm-up class failed; the test JVM does not checkpoint");
      return;
    }
    logEvent("the warm-up class ran; checkpointing the test JVM");
    printNativeMemorySummary();
    try {
      org.crac.Core.checkpointRestore();
    } catch (Exception failure) {
      checkpointFailure = failure;
      logEvent("the test JVM could not checkpoint");
      failure.printStackTrace(System.out);
      return;
    }
    logEvent("restored the test JVM");
    String selection = System.getenv(SELECTION_VARIABLE);
    if (selection == null) {
      throw new IllegalStateException("The restored JVM's environment is missing " + SELECTION_VARIABLE);
    }
    restoredSelection = Set.copyOf(splitTestClasses(selection));
  }

  /**
   * Prints the JVM's native memory summary ({@code VM.native_memory summary}) when it tracks its
   * native memory ({@code -XX:NativeMemoryTracking}): what the checkpoint image holds besides the
   * heap. The checkpoint ends the JVM without running its exit, so this is the summary's one chance.
   */
  private static void printNativeMemorySummary() {
    String tracking =
        ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
            .getVMOption("NativeMemoryTracking")
            .getValue();
    if (tracking.equals("off")) {
      return;
    }
    try {
      Object summary =
          ManagementFactory.getPlatformMBeanServer()
              .invoke(
                  new ObjectName("com.sun.management:type=DiagnosticCommand"),
                  "vmNativeMemory",
                  new Object[] {new String[] {"summary"}},
                  new String[] {String[].class.getName()});
      logEvent("native memory before the checkpoint:");
      System.out.println(summary);
    } catch (JMException failure) {
      throw new IllegalStateException("The JVM's native memory summary is unavailable", failure);
    }
  }

  static boolean isRestored() {
    return restoredSelection != null;
  }

  static Exception checkpointFailure() {
    return checkpointFailure;
  }

  static boolean isSelected(String testClass) {
    return restoredSelection.contains(testClass);
  }

  static List<String> splitTestClasses(String testClasses) {
    return Arrays.stream(testClasses.split(",")).filter(testClass -> !testClass.isEmpty()).toList();
  }

  static void logEvent(String event) {
    System.out.printf(
        "%s Quarkus test JVM: %s (pid %d)%n",
        UTC_TIMESTAMP.format(Instant.now()), event, ProcessHandle.current().pid());
  }
}
