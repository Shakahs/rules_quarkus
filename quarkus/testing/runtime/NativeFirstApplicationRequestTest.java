package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

@QuarkusTest
public class NativeFirstApplicationRequestTest {
  @Inject SessionApplicationLifecycle applicationLifecycle;

  @Test
  void retainApplicationAcrossNativeLaunchers() throws Exception {
    assertEquals(1, Integer.getInteger("rules.quarkus.fixture.application.starts", 0));
    assertEquals(0, Integer.getInteger("rules.quarkus.fixture.application.stops", 0));
    String identity = applicationLifecycle.getApplicationIdentity();
    System.out.println("Quarkus fixture application: " + identity);
    String previous = System.getProperty("rules.quarkus.fixture.native-identity", identity);
    assertEquals(previous, identity);
    System.setProperty("rules.quarkus.fixture.native-identity", identity);
    Files.writeString(Path.of(System.getenv("TEST_TMPDIR"), "first-application.txt"), identity);
  }
}
