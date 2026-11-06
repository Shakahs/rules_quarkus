package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

@QuarkusTest
public class FirstApplicationRequestTest {
  @Inject SessionApplicationLifecycle applicationLifecycle;

  @Test
  void recordFirstApplicationIdentity() {
    assertTrue(io.quarkus.test.junit.AbstractQuarkusTestWithContextExtension.class
        .getProtectionDomain().getCodeSource().getLocation().toString()
        .endsWith("/session_lifecycle.jar"));
    assertEquals(1, Integer.getInteger("rules.quarkus.fixture.application.starts", 0));
    assertEquals(0, Integer.getInteger("rules.quarkus.fixture.application.stops", 0));
    System.setProperty(
        "rules.quarkus.fixture.application.identity", applicationLifecycle.getApplicationIdentity());
  }
}
