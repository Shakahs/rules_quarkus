package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

/**
 * A test class of another target with the first one's module structure: the runtime switches its
 * session to this target's classes, as dev mode's hot reload does.
 */
@QuarkusTest
public class SecondTestClassRequestTest {
  @Inject SessionApplicationLifecycle applicationLifecycle;

  @Test
  void runInTheFirstTestClassJvm() throws Exception {
    assertNotNull(applicationLifecycle.getApplicationIdentity());
    TestClassRequestRecord.assertRunsAfterFirstTestClass();
  }
}
