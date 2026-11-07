package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The first test class a resident test-mode runtime runs: it starts the runtime's session. */
@QuarkusTest
public class FirstTestClassRequestTest {
  /** The dev session whose generations the test-mode runtime's modules run from. */
  private static final String SESSION_PROPERTY = "rules_quarkus.dev.session";

  @Inject SessionApplicationLifecycle applicationLifecycle;

  @Test
  void runFromTheRuntimeStagedOutsideTheWorkspace() throws Exception {
    assertTrue(Path.of(System.getProperty("java.home")).startsWith("/tmp/rules-quarkus"));
    // Quarkus defines transformed test classes from memory ("quarkus:" resources, no code source
    // location), so the class files are checked where the session holds them.
    Path session = Path.of(System.getProperty(SESSION_PROPERTY));
    assertTrue(session.startsWith("/tmp/rules-quarkus"), session.toString());
    String classFile = getClass().getSimpleName() + ".class";
    try (Stream<Path> sessionFiles = Files.walk(session)) {
      assertTrue(sessionFiles.anyMatch(path -> path.getFileName().toString().equals(classFile)),
          session.toString());
    }
    assertNotNull(applicationLifecycle.getApplicationIdentity());
    TestClassRequestRecord.recordFirstTestClass();
  }
}
