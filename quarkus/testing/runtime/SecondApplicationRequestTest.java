package com.clementguillot.quarkifier.testing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

@QuarkusTest
public class SecondApplicationRequestTest {
  @Inject SessionApplicationLifecycle applicationLifecycle;

  @Test
  void reuseFirstApplicationInstance() {
    String firstIdentity = System.getProperty("rules.quarkus.fixture.application.identity");
    assertNotNull(firstIdentity);
    assertEquals(firstIdentity, applicationLifecycle.getApplicationIdentity());
    assertEquals(1, Integer.getInteger("rules.quarkus.fixture.application.starts", 0));
    assertEquals(0, Integer.getInteger("rules.quarkus.fixture.application.stops", 0));
  }
}
