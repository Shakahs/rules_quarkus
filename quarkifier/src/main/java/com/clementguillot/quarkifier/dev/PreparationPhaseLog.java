package com.clementguillot.quarkifier.dev;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import org.jboss.logging.Logger;

/**
 * Times the phases of a test action's preparation for the resident Quarkus test-mode runtime
 * ({@link TestRuntimeSession}) in the action's log.
 *
 * <p>Each line carries its own UTC timestamp with milliseconds, as the test launcher's phase lines
 * and the Quarkus log time theirs: the quarkifier's console format prints none.
 */
public final class PreparationPhaseLog {

  private static final Logger LOGGER = Logger.getLogger(PreparationPhaseLog.class);
  private static final DateTimeFormatter UTC_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private PreparationPhaseLog() {}

  /**
   * Logs that the preparation enters {@code phase}.
   *
   * @param phase what the preparation does next
   */
  public static void logPreparationPhase(String phase) {
    LOGGER.infof("%s test-runtime: %s", UTC_TIMESTAMP.format(Instant.now()), phase);
  }
}
