package com.clementguillot.quarkifier.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises the generated native test launchers and their independent report destinations. */
public class NativeTestLauncherTest {
  @TempDir Path temporaryDirectory;

  @Test
  void recordFreshRuntimeWhenReuseIsDisabled() throws Exception {
    executeLauncher("REUSE_DISABLED_TEST", "disabled");
    assertEquals("reused: false\nresult: reuse-disabled\n",
        Files.readString(resolveRequestOutputs("disabled").resolve("runtime-reuse.txt")));
    assertEquals("runtime-reuse.txt\nreused: false\nresult: reuse-disabled\n",
        Files.readString(temporaryDirectory.resolve("disabled-annotations/runtime-reuse.part")));
  }

  @Test
  void reuseApplicationThroughGeneratedNativeLaunchers() throws Exception {
    String firstOutput = executeLauncher("FIRST_NATIVE_TEST", "first");
    assertTrue(firstOutput.contains("Quarkus runtime "), firstOutput);
    String firstReport = Files.readString(temporaryDirectory.resolve("first.xml"));
    String secondOutput = executeLauncher("SECOND_NATIVE_TEST", "second");
    assertTrue(secondOutput.contains("Quarkus runtime reused:"), secondOutput);
    String secondReuseEvidence = Files.readString(
        resolveRequestOutputs("second").resolve("runtime-reuse.txt"));
    assertTrue(secondReuseEvidence.startsWith("reused: true\nresult: reused\n"), secondReuseEvidence);
    String firstReuseEvidence = Files.readString(
        resolveRequestOutputs("first").resolve("runtime-reuse.txt"));
    assertTrue(firstReuseEvidence.contains("\nruntime identity: "), firstReuseEvidence);
    assertEquals(firstReuseEvidence.replace("reused: false\n", "reused: true\n")
        .replace("result: started\n", "result: reused\n"), secondReuseEvidence);
    assertEquals("runtime-reuse.txt\n" + secondReuseEvidence,
        Files.readString(temporaryDirectory.resolve("second-annotations/runtime-reuse.part")));
    assertFalse(secondOutput.contains("Installed features:"), secondOutput);
    assertEquals(firstReport, Files.readString(temporaryDirectory.resolve("first.xml")));
    String secondReport = Files.readString(temporaryDirectory.resolve("second.xml"));
    assertTrue(secondReport.contains("retainApplicationForAnotherNativeTarget"), secondReport);
    assertFalse(secondReport.contains("retainApplicationAcrossNativeLaunchers"), secondReport);
    assertEquals(
        Files.readString(temporaryDirectory.resolve("first/first-application.txt")),
        Files.readString(temporaryDirectory.resolve("second/second-application.txt")));
    assertFalse(Files.exists(temporaryDirectory.resolve("first/second-application.txt")));
  }

  private String executeLauncher(String launcherVariable, String requestName) throws Exception {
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
      assertTrue(process.waitFor(180, TimeUnit.SECONDS), "Native launcher timed out");
      String output = Files.readString(log);
      System.out.println(output);
      assertEquals(0, process.exitValue(), output);
      return output;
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
