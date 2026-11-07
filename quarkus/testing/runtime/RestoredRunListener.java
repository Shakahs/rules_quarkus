package com.clementguillot.quarkifier.testing.runtime;

import java.util.List;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.reporting.FileEntry;
import org.junit.platform.engine.reporting.ReportEntry;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/**
 * Reports the test checkpoint's execution as the restoring action ran it: the listeners it wraps
 * see the execution's start and its engines, and, of its classes, only what happens after the JVM
 * is restored. The warm-up class, which ran in the checkpoint action, is reported skipped; a test
 * or container of it that did not succeed is recorded ({@link
 * TestJvmCheckpoint#recordWarmUpFailure}), so the JVM never checkpoints and the action fails.
 */
final class RestoredRunListener implements TestExecutionListener {
  private final List<TestExecutionListener> restoredRunListeners;
  private final String warmUpClass;
  private TestPlan testPlan;
  private boolean warmUpClassReported;

  RestoredRunListener(List<TestExecutionListener> restoredRunListeners, String warmUpClass) {
    this.restoredRunListeners = List.copyOf(restoredRunListeners);
    this.warmUpClass = warmUpClass;
  }

  @Override
  public void testPlanExecutionStarted(TestPlan testPlan) {
    this.testPlan = testPlan;
    restoredRunListeners.forEach(listener -> listener.testPlanExecutionStarted(testPlan));
  }

  @Override
  public void testPlanExecutionFinished(TestPlan testPlan) {
    reportWarmUpClassSkipped();
    restoredRunListeners.forEach(listener -> listener.testPlanExecutionFinished(testPlan));
  }

  @Override
  public void dynamicTestRegistered(TestIdentifier testIdentifier) {
    if (isReported(testIdentifier)) {
      restoredRunListeners.forEach(listener -> listener.dynamicTestRegistered(testIdentifier));
    }
  }

  @Override
  public void executionSkipped(TestIdentifier testIdentifier, String reason) {
    if (isReported(testIdentifier)) {
      restoredRunListeners.forEach(listener -> listener.executionSkipped(testIdentifier, reason));
    }
  }

  @Override
  public void executionStarted(TestIdentifier testIdentifier) {
    if (isReported(testIdentifier)) {
      restoredRunListeners.forEach(listener -> listener.executionStarted(testIdentifier));
    }
  }

  @Override
  public void executionFinished(TestIdentifier testIdentifier, TestExecutionResult result) {
    // Before the restore, only the warm-up class runs: what it did not pass stops the checkpoint.
    if (!TestJvmCheckpoint.isRestored()
        && testIdentifier.getParentId().isPresent()
        && result.getStatus() != TestExecutionResult.Status.SUCCESSFUL) {
      TestJvmCheckpoint.recordWarmUpFailure(testIdentifier.getUniqueId(), result);
    }
    if (isReported(testIdentifier)) {
      restoredRunListeners.forEach(listener -> listener.executionFinished(testIdentifier, result));
    }
  }

  @Override
  public void reportingEntryPublished(TestIdentifier testIdentifier, ReportEntry entry) {
    if (isReported(testIdentifier)) {
      restoredRunListeners.forEach(listener -> listener.reportingEntryPublished(testIdentifier, entry));
    }
  }

  @Override
  public void fileEntryPublished(TestIdentifier testIdentifier, FileEntry file) {
    if (isReported(testIdentifier)) {
      restoredRunListeners.forEach(listener -> listener.fileEntryPublished(testIdentifier, file));
    }
  }

  /** An engine's events are reported; a class's once the JVM is restored. */
  private boolean isReported(TestIdentifier testIdentifier) {
    if (testIdentifier.getParentId().isEmpty()) {
      return true;
    }
    if (!TestJvmCheckpoint.isRestored()) {
      return false;
    }
    reportWarmUpClassSkipped();
    return true;
  }

  private void reportWarmUpClassSkipped() {
    if (warmUpClassReported || !TestJvmCheckpoint.isRestored()) {
      return;
    }
    warmUpClassReported = true;
    testPlan.getRoots().stream()
        .flatMap(engine -> testPlan.getChildren(engine).stream())
        .filter(
            testClass ->
                testClass.getSource().orElse(null) instanceof ClassSource source
                    && source.getClassName().equals(warmUpClass))
        .forEach(
            testClass ->
                restoredRunListeners.forEach(
                    listener ->
                        listener.executionSkipped(
                            testClass, "Ran in the test checkpoint action, before the checkpoint")));
  }
}
