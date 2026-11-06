package com.clementguillot.quarkifier.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.console.command.SessionConsoleCommand;

class SessionConsoleCommandTest {
  @TempDir Path reports;

  @Test
  void retainSessionStateAcrossClassesAndKeepReportsSeparate() throws Exception {
    SessionResource.starts = 0;
    SessionResource.closes = 0;
    StringWriter log = new StringWriter();
    PrintWriter writer = new PrintWriter(log);
    Path firstReports = reports.resolve("first");
    Path secondReports = reports.resolve("second");
    try (SessionConsoleCommand session = new SessionConsoleCommand()) {
      assertEquals(0, executeClass(session, FirstRequest.class, firstReports, writer), log.toString());
      Path firstXml = firstReports.resolve("TEST-junit-jupiter.xml");
      String firstResult = Files.readString(firstXml);
      assertEquals(1, SessionResource.starts);
      assertEquals(0, SessionResource.closes);
      assertEquals(0, executeClass(session, SecondRequest.class, secondReports, writer), log.toString());
      assertEquals(firstResult, Files.readString(firstXml));
      String secondResult = Files.readString(secondReports.resolve("TEST-junit-jupiter.xml"));
      assertTrue(secondResult.contains("secondRequestUsesSession"));
      assertFalse(secondResult.contains("firstRequestUsesSession"));
      assertEquals(1, SessionResource.starts);
      assertEquals(0, SessionResource.closes);
    }
    assertEquals(1, SessionResource.closes);
  }

  @Test
  void reportFailureAndExecuteNextRequest() {
    StringWriter log = new StringWriter();
    PrintWriter writer = new PrintWriter(log);
    try (SessionConsoleCommand session = new SessionConsoleCommand()) {
      assertEquals(1, executeClass(session, FailingRequest.class, reports.resolve("failed"), writer));
      assertEquals(0, executeClass(session, FirstRequest.class, reports.resolve("passed"), writer));
    }
  }

  private static int executeClass(
      SessionConsoleCommand session, Class<?> testClass, Path reports, PrintWriter writer) {
    return session.execute(
        writer,
        writer,
        "execute",
        "--select-class=" + testClass.getName(),
        "--reports-dir=" + reports,
        "--fail-if-no-tests",
        "--disable-ansi-colors");
  }

  public static final class SessionResource implements AutoCloseable {
    static int starts;
    static int closes;

    SessionResource() {
      starts++;
    }

    @Override
    public void close() {
      closes++;
    }
  }

  public static final class SessionExtension implements BeforeEachCallback {
    @Override
    public void beforeEach(ExtensionContext context) {
      context
          .getStore(ExtensionContext.StoreScope.LAUNCHER_SESSION, ExtensionContext.Namespace.GLOBAL)
          .getOrComputeIfAbsent(SessionResource.class, key -> new SessionResource());
    }
  }

  @ExtendWith(SessionExtension.class)
  public static class FirstRequest {
    @Test
    void firstRequestUsesSession() {}
  }

  @ExtendWith(SessionExtension.class)
  public static class SecondRequest {
    @Test
    void secondRequestUsesSession() {}
  }

  public static class FailingRequest {
    @Test
    void reportExpectedFailure() {
      throw new AssertionError("intentional failure inside the request fixture");
    }
  }
}
