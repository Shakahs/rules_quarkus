package com.clementguillot.quarkifier.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.clementguillot.quarkifier.testing.runtime.GuestTestWorker;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises Quarkus itself across separate discovery/execution requests. */
public class SessionQuarkusApplicationTest {
  @TempDir Path reports;

  @Test
  void retainInjectedApplicationAcrossSeparateClassRequests() throws Exception {
    Path firstReport = reports.resolve("first/TEST-junit-jupiter.xml");
    Path endpoint = reports.resolve("worker.sock");
    Path workerLog = reports.resolve("worker.log");
    Path lifecycleFile = reports.resolve("application-lifecycle.txt");
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
    command.add("-Drules.quarkus.fixture.lifecycle-file=" + lifecycleFile);
    command.addAll(List.of("-cp", System.getProperty("java.class.path"),
        GuestTestWorker.class.getName(), "serve", endpoint.toString()));
    Process worker = new ProcessBuilder(command)
        .redirectErrorStream(true).redirectOutput(workerLog.toFile()).start();
    try {
      long startupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (!Files.exists(endpoint) && worker.isAlive() && System.nanoTime() < startupDeadline) {
        Thread.sleep(20);
      }
      assertTrue(Files.exists(endpoint) && worker.isAlive(), Files.readString(workerLog));
      ClientResult firstResponse = executeRequest(endpoint, "FirstApplicationRequestTest", "first");
      assertEquals(0, firstResponse.exitCode(), firstResponse.output());
      assertTrue(firstResponse.output().contains("Installed features: [cdi]"), firstResponse.output());
      assertEquals(1, Files.readAllLines(lifecycleFile).size());
      String firstXml = Files.readString(firstReport);
      ClientResult failedResponse = executeRequest(endpoint, "FailedApplicationRequestTest", "failed");
      assertEquals(1, failedResponse.exitCode(), failedResponse.output());
      assertTrue(failedResponse.output().contains("Intentional guest worker request failure"), failedResponse.output());
      assertEquals(1, Files.readAllLines(lifecycleFile).size());
      ClientResult secondResponse = executeRequest(endpoint, "SecondApplicationRequestTest", "second");
      assertEquals(0, secondResponse.exitCode(), secondResponse.output());
      assertEquals(firstXml, Files.readString(firstReport));
      String secondXml = Files.readString(reports.resolve("second/TEST-junit-jupiter.xml"));
      assertTrue(secondXml.contains("reuseFirstApplicationInstance"));
      assertFalse(secondXml.contains("recordFirstApplicationIdentity"));
      assertFalse(secondResponse.output().contains("Intentional guest worker request failure"));
      assertFalse(secondResponse.output().contains("Installed features: [cdi]"));
      assertEquals(1, Files.readAllLines(lifecycleFile).size());
      assertEquals(0, GuestTestWorker.executeRequest(endpoint, List.of("--shutdown-worker")).getExitCode());
      assertEquals(2, Files.readAllLines(lifecycleFile).size(), "Shutdown must finish before its response");
      assertTrue(worker.waitFor(30, TimeUnit.SECONDS), Files.readString(workerLog));
    } finally {
      if (worker.isAlive()) {
        worker.destroyForcibly();
        worker.waitFor();
      }
    }
    List<String> lifecycleEvents = Files.readAllLines(lifecycleFile);
    assertEquals(2, lifecycleEvents.size());
    assertTrue(lifecycleEvents.get(0).startsWith("started "));
    assertEquals(lifecycleEvents.get(0).replace("started ", "stopped "), lifecycleEvents.get(1));
  }

  private record ClientResult(int exitCode, String output) {}

  private ClientResult executeRequest(Path endpoint, String testClass, String reportDirectory)
      throws Exception {
    Path clientLog = reports.resolve(reportDirectory + "-client.log");
    Process client = new ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-cp", System.getProperty("java.class.path"),
        GuestTestWorker.class.getName(),
        "execute", endpoint.toString(),
        "execute",
        "--select-class=com.clementguillot.quarkifier.testing.application." + testClass,
        "--reports-dir=" + reports.resolve(reportDirectory),
        "--fail-if-no-tests",
        "--disable-ansi-colors")
        .redirectErrorStream(true)
        .redirectOutput(clientLog.toFile())
        .start();
    try {
      assertTrue(client.waitFor(90, TimeUnit.SECONDS), "Guest test client did not finish");
      return new ClientResult(client.exitValue(), Files.readString(clientLog));
    } finally {
      if (client.isAlive()) {
        client.destroyForcibly();
        client.waitFor();
      }
    }
  }
}
