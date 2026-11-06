package com.clementguillot.quarkifier.testing.application;

import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** A real CDI application instance whose identity survives separate JUnit requests. */
@ApplicationScoped
public class SessionApplicationLifecycle {
  private final String applicationIdentity = UUID.randomUUID().toString();

  public String getApplicationIdentity() {
    return applicationIdentity;
  }

  void recordApplicationStartup(@Observes StartupEvent event) {
    incrementLifecycleCount("rules.quarkus.fixture.application.starts");
    recordLifecycleEvent("started");
  }

  void recordApplicationShutdown(@Observes ShutdownEvent event) {
    incrementLifecycleCount("rules.quarkus.fixture.application.stops");
    recordLifecycleEvent("stopped");
  }

  private void recordLifecycleEvent(String event) {
    String lifecycleFile = System.getProperty("rules.quarkus.fixture.lifecycle-file");
    if (lifecycleFile != null) {
      try {
        Files.writeString(Path.of(lifecycleFile), event + " " + applicationIdentity + "\n",
            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    }
  }

  private static void incrementLifecycleCount(String property) {
    System.setProperty(property, Integer.toString(Integer.getInteger(property, 0) + 1));
  }
}
