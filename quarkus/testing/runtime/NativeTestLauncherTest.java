package com.clementguillot.quarkifier.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs separate quarkus_test targets' generated launchers one after another, as consecutive Bazel
 * test actions on one guest run them, and checks they share one resident Quarkus test-mode runtime.
 */
public class NativeTestLauncherTest {
  @TempDir Path temporaryDirectory;

  private record LauncherResult(int exitCode, String output) {}

  @Test
  void recordFreshRuntimeWhenReuseIsDisabled() throws Exception {
    LauncherResult result = executeLauncher("REUSE_DISABLED_TEST", "disabled");
    assertEquals(0, result.exitCode(), result.output());
    assertEquals("reused: false\nresult: reuse-disabled\n",
        Files.readString(resolveRequestOutputs("disabled").resolve("runtime-reuse.txt")));
    assertEquals("runtime-reuse.txt\nreused: false\nresult: reuse-disabled\n",
        Files.readString(temporaryDirectory.resolve("disabled-annotations/runtime-reuse.part")));
  }

  @Test
  void runSeparateTestClassTargetsInOneTestModeRuntime() throws Exception {
    LauncherResult first = executeLauncher("FIRST_TEST_CLASS_TEST", "first");
    assertEquals(0, first.exitCode(), first.output());
    String firstEvidence = reuseEvidence("first");
    assertTrue(firstEvidence.startsWith("reused: false\nresult: started\nsession: bootstrap\n"), firstEvidence);
    String identity = firstEvidence.substring(firstEvidence.indexOf("runtime identity: "));

    LauncherResult failed = executeLauncher("FAILED_TEST_CLASS_TEST", "failed");
    assertEquals(1, failed.exitCode(), failed.output());
    assertTrue(failed.output().contains("Intentional test-mode runtime request failure"), failed.output());
    assertEquals("reused: true\nresult: reused\nsession: hot-reload\n" + identity, reuseEvidence("failed"));

    LauncherResult second = executeLauncher("SECOND_TEST_CLASS_TEST", "second");
    assertEquals(0, second.exitCode(), second.output());
    assertEquals("reused: true\nresult: reused\nsession: hot-reload\n" + identity, reuseEvidence("second"));
    assertEquals("runtime-reuse.txt\n" + reuseEvidence("second"),
        Files.readString(temporaryDirectory.resolve("second-annotations/runtime-reuse.part")));
    assertFalse(second.output().contains("Intentional test-mode runtime request failure"), second.output());

    LauncherResult disabled = executeLauncher("DISABLED_TEST_CLASS_TEST", "disabled-class");
    assertEquals(0, disabled.exitCode(), disabled.output());
    assertEquals("reused: true\nresult: reused\nsession: hot-reload\n" + identity,
        reuseEvidence("disabled-class"));
    String disabledReport = Files.readString(temporaryDirectory.resolve("disabled-class.xml"));
    assertTrue(disabledReport.contains("<skipped"), disabledReport);
    assertFalse(disabledReport.contains("<failure"), disabledReport);

    LauncherResult fixtureLibrary = executeLauncher("FIXTURE_LIBRARY_TEST", "fixture-library");
    assertEquals(0, fixtureLibrary.exitCode(), fixtureLibrary.output());
    assertEquals("reused: true\nresult: reused\nsession: bootstrap\n" + identity,
        reuseEvidence("fixture-library"));

    String firstJvm = Files.readString(temporaryDirectory.resolve("first/test-class-jvm.txt"));
    assertEquals(firstJvm, Files.readString(temporaryDirectory.resolve("second/test-class-jvm.txt")));
    assertEquals(firstJvm, Files.readString(temporaryDirectory.resolve("fixture-library/test-class-jvm.txt")));

    String firstReport = Files.readString(temporaryDirectory.resolve("first.xml"));
    assertTrue(firstReport.contains("runFromTheRuntimeStagedOutsideTheWorkspace"), firstReport);
    String failedReport = Files.readString(temporaryDirectory.resolve("failed.xml"));
    assertTrue(failedReport.contains("<failure"), failedReport);
    String secondReport = Files.readString(temporaryDirectory.resolve("second.xml"));
    assertTrue(secondReport.contains("runInTheFirstTestClassJvm"), secondReport);
    assertFalse(secondReport.contains("runFromTheRuntimeStagedOutsideTheWorkspace"), secondReport);
    assertFalse(secondReport.contains("<failure"), secondReport);
  }

  private String reuseEvidence(String requestName) throws Exception {
    return Files.readString(resolveRequestOutputs(requestName).resolve("runtime-reuse.txt"));
  }

  private LauncherResult executeLauncher(String launcherVariable, String requestName) throws Exception {
    Path log = temporaryDirectory.resolve(requestName + ".log");
    ProcessBuilder command = new ProcessBuilder(
        Path.of(System.getenv(launcherVariable)).toAbsolutePath().toString());
    command.environment().put("TEST_TMPDIR",
        Files.createDirectories(temporaryDirectory.resolve(requestName)).toString());
    command.environment().put("XML_OUTPUT_FILE",
        temporaryDirectory.resolve(requestName + ".xml").toString());
    command.environment().put("TEST_UNDECLARED_OUTPUTS_DIR",
        resolveRequestOutputs(requestName).toString());
    command.environment().put("TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR",
        temporaryDirectory.resolve(requestName + "-annotations").toString());
    Process process = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
    try {
      assertTrue(process.waitFor(240, TimeUnit.SECONDS), "Test launcher timed out");
      String output = Files.readString(log);
      System.out.println(output);
      return new LauncherResult(process.exitValue(), output);
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
        process.waitFor();
      }
    }
  }

  private Path resolveRequestOutputs(String requestName) {
    return Path.of(System.getenv("TEST_UNDECLARED_OUTPUTS_DIR"))
        .toAbsolutePath().resolve(requestName);
  }
}
