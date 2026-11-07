package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.fail;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/**
 * A test class disabled as a whole: JUnit skips the class and never reports its tests, and its
 * action passes with the class reported as skipped, as JUnit's console launcher passes it.
 */
@QuarkusTest
@Disabled("A test class disabled as a whole")
public class DisabledTestClassRequestTest {
  @Test
  void neverRunWhileTheClassIsDisabled() {
    fail("A disabled test class ran");
  }
}
