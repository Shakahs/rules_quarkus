package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

/** A test class run by the direct launcher of a target with runtime reuse disabled. */
@QuarkusTest
public class DirectLauncherRequestTest {
  @Inject SessionApplicationLifecycle applicationLifecycle;

  @Test
  void runInAFreshJvm() {
    assertNotNull(applicationLifecycle.getApplicationIdentity());
  }
}
