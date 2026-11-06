package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

@QuarkusTest
public class NativeSecondApplicationRequestTest {
  @Inject SessionApplicationLifecycle applicationLifecycle;

  @Test
  void retainApplicationForAnotherNativeTarget() throws Exception {
    assertTrue(Path.of(System.getProperty("java.home")).startsWith("/tmp/rules-quarkus"));
    assertTrue(Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI())
        .startsWith("/tmp/rules-quarkus"));
    assertEquals(1, Integer.getInteger("rules.quarkus.fixture.application.starts", 0));
    assertEquals(0, Integer.getInteger("rules.quarkus.fixture.application.stops", 0));
    String identity = applicationLifecycle.getApplicationIdentity();
    System.out.println("Quarkus fixture application: " + identity);
    assertEquals(System.getProperty("rules.quarkus.fixture.native-identity", identity), identity);
    System.setProperty("rules.quarkus.fixture.native-identity", identity);
    Files.writeString(Path.of(System.getenv("TEST_TMPDIR"), "second-application.txt"), identity);
  }
}
