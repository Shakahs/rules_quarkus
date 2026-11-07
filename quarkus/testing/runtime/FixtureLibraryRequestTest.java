package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

/**
 * A test class whose target adds a test fixture library, so its module structure differs from the
 * others': the runtime starts a new session for it in the same JVM.
 */
@QuarkusTest
public class FixtureLibraryRequestTest {
  @Inject SessionApplicationLifecycle applicationLifecycle;

  @Test
  void runWithAnAdditionalFixtureLibraryInTheSameJvm() throws Exception {
    assertNotNull(applicationLifecycle.getApplicationIdentity());
    assertEquals("request fixture", RequestFixtureLibrary.describeFixture());
    TestClassRequestRecord.assertRunsAfterFirstTestClass();
  }
}
