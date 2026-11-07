package com.clementguillot.quarkifier.testing.runtime;

import java.util.Comparator;
import org.junit.jupiter.api.ClassDescriptor;
import org.junit.jupiter.api.ClassOrderer;
import org.junit.jupiter.api.ClassOrdererContext;

/**
 * The test checkpoint's secondary class order (quarkus-junit's {@code
 * junit.quarkus.orderer.secondary-orderer}): the warm-up class first, then the others by name.
 *
 * <p>quarkus-junit's {@code QuarkusTestProfileAwareClassOrderer} sorts by this order first, then
 * groups the classes by application and runs each group from its earliest class: the warm-up
 * class's group runs first, the warm-up class at its head, so the JVM runs it before it
 * checkpoints ({@link WarmUpCheckpointCondition}).
 */
public final class WarmUpClassOrderer implements ClassOrderer {

  @Override
  public void orderClasses(ClassOrdererContext context) {
    String warmUpClass =
        context
            .getConfigurationParameter(TestJvmCheckpoint.WARM_UP_CLASS_PARAMETER)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "The test checkpoint names no " + TestJvmCheckpoint.WARM_UP_CLASS_PARAMETER));
    context
        .getClassDescriptors()
        .sort(
            Comparator.comparing(
                    (ClassDescriptor descriptor) ->
                        !descriptor.getTestClass().getName().equals(warmUpClass))
                .thenComparing(descriptor -> descriptor.getTestClass().getName()));
  }
}
