package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.fail;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

/** An intentionally failing request: its action fails, and the runtime serves the next one. */
@QuarkusTest
public class FailedTestClassRequestTest {
  @Test
  void reportIntentionalFailure() {
    fail("Intentional test-mode runtime request failure");
  }
}
