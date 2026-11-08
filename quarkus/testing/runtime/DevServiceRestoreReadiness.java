package com.clementguillot.quarkifier.testing.runtime;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.crac.Context;
import org.crac.Core;
import org.crac.Resource;

/** Waits for the launcher's Dev Services before subsequent application restore callbacks run. */
public final class DevServiceRestoreReadiness implements Resource {
  // CRaC keeps weak references to registered resources.
  private static final DevServiceRestoreReadiness READINESS_HOOK = new DevServiceRestoreReadiness();

  private DevServiceRestoreReadiness() {}

  /** Registers before Quarkus starts: CRaC invokes afterRestore in registration order. */
  public static void registerReadinessHook() {
    Core.getGlobalContext().register(READINESS_HOOK);
  }

  @Override
  public void beforeCheckpoint(Context<? extends Resource> context) {}

  @Override
  public void afterRestore(Context<? extends Resource> context) throws Exception {
    // Read the restoring action's environment, not the checkpoint action's.
    String readinessPipe = System.getenv("QUARKUS_TEST_DEV_SERVICES_READY_PIPE");
    if (readinessPipe == null) {
      return;
    }
    long started = System.nanoTime();
    System.out.printf("%s Quarkus restore: waiting for Dev Services/database readiness%n", Instant.now());
    try (InputStream signal = Files.newInputStream(Path.of(readinessPipe))) {
      if (signal.read() != '1') {
        throw new IllegalStateException("The launcher did not signal Dev Services readiness");
      }
    }
    System.out.printf(
        "%s Quarkus restore: Dev Services/database readiness received; waited %d ms; resuming application restore callbacks%n",
        Instant.now(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
  }
}
