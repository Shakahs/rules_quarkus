package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * What the fixture's test classes record in the resident JVM, and check of each other: they are
 * separate test targets, compiled into separate libraries, and must run in that one JVM.
 */
public final class TestClassRequestRecord {
  private static final String FIRST_CLASS_JVM = "rules.quarkus.fixture.first-class-jvm";
  private static final String FIRST_TEST_CLASS =
      "com.clementguillot.quarkifier.testing.application.FirstTestClassRequestTest";

  private TestClassRequestRecord() {}

  /** Records that the first test class ran in this JVM, for the action's checks too. */
  public static void recordFirstTestClass() throws Exception {
    System.setProperty(FIRST_CLASS_JVM, currentJvm());
    recordTestClassJvm();
  }

  /**
   * Asserts that the first test class ran in this JVM, and that its class is not among this
   * request's test classes, which are the requesting target's own.
   */
  public static void assertRunsAfterFirstTestClass() throws Exception {
    assertEquals(System.getProperty(FIRST_CLASS_JVM), currentJvm());
    assertThrows(
        ClassNotFoundException.class,
        () -> Class.forName(FIRST_TEST_CLASS, false, Thread.currentThread().getContextClassLoader()));
    recordTestClassJvm();
  }

  private static void recordTestClassJvm() throws Exception {
    Files.writeString(Path.of(System.getenv("TEST_TMPDIR"), "test-class-jvm.txt"), currentJvm());
  }

  private static String currentJvm() {
    return ProcessHandle.current().pid() + "@" + ManagementFactory.getRuntimeMXBean().getStartTime();
  }
}
