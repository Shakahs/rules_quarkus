package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

/** An intentionally failing worker request; the outer regression verifies its result. */
@QuarkusTest
public class FailedApplicationRequestTest {
  @Inject SessionApplicationLifecycle applicationLifecycle;

  @Test
  void reportFailureWithoutClosingApplication() {
    assertEquals(System.getProperty("rules.quarkus.fixture.application.identity"), applicationLifecycle.getApplicationIdentity());
    fail("Intentional guest worker request failure");
  }
}
