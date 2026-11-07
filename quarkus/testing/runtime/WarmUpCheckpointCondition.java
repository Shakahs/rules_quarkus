package com.clementguillot.quarkifier.testing.runtime;

import static org.junit.jupiter.api.extension.ConditionEvaluationResult.disabled;
import static org.junit.jupiter.api.extension.ConditionEvaluationResult.enabled;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Checkpoints the test JVM between the suite's warm-up class and the class after it, and then runs
 * only the restoring action's classes.
 *
 * <p>The suite runs in one JUnit execution, its warm-up class first ({@link WarmUpClassOrderer}).
 * quarkus-junit keeps a started application in the execution's root store until the execution
 * ends, so when the class after the warm-up class is evaluated, the warm-up class's application is
 * still running: the JVM checkpoints there ({@link TestJvmCheckpoint}). In the restored JVM, every
 * class the restoring action did not select is disabled, and a selected class with the warm-up
 * class's test profile and resources runs in the running application.
 *
 * <p>JUnit Jupiter auto-detects it in the test checkpoint's execution alone ({@code
 * junit.jupiter.extensions.autodetection.include}).
 */
public final class WarmUpCheckpointCondition implements ExecutionCondition {

  @Override
  public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
    if (context.getTestClass().isEmpty() || context.getTestMethod().isPresent()) {
      return enabled("The test checkpoint selects classes");
    }
    String testClass = topLevelClass(context.getRequiredTestClass()).getName();
    if (!TestJvmCheckpoint.isRestored()) {
      String warmUpClass =
          context
              .getConfigurationParameter(TestJvmCheckpoint.WARM_UP_CLASS_PARAMETER)
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "The test checkpoint names no " + TestJvmCheckpoint.WARM_UP_CLASS_PARAMETER));
      if (testClass.equals(warmUpClass)) {
        return enabled("The warm-up class runs before the checkpoint");
      }
      TestJvmCheckpoint.checkpointAndRestore();
      if (TestJvmCheckpoint.checkpointFailure() != null) {
        return disabled("The test JVM could not checkpoint");
      }
    }
    return TestJvmCheckpoint.isSelected(testClass)
        ? enabled("Selected by this test action")
        : disabled("Not selected by this test action");
  }

  private static Class<?> topLevelClass(Class<?> testClass) {
    Class<?> enclosing = testClass;
    while (enclosing.getEnclosingClass() != null) {
      enclosing = enclosing.getEnclosingClass();
    }
    return enclosing;
  }
}
