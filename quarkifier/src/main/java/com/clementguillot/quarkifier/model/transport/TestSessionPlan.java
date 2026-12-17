package com.clementguillot.quarkifier.model.transport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * What {@code plan-test-session} computes for a test action's request to the resident Quarkus
 * test-mode runtime, from its suite's model, its test classes and its staged files: the identity of the
 * session's structure and the session's dev modules. An action whose session the runtime already
 * runs reads neither its application model nor its test targets' class files.
 *
 * @param structure the session's structure identity ({@code ResidentTestRuntimeSession.structureIdentity})
 * @param modules the session's dev modules, in session order: the application's and its reloadable
 *     workspace dependencies', the test classes of the test targets holding the action's classes,
 *     then the workspace artifacts only the tests reach
 */
public record TestSessionPlan(String structure, List<DevModuleDeclaration> modules) {

  public TestSessionPlan {
    modules = List.copyOf(modules);
  }

  /** Reads the plan at {@code path}. */
  public static TestSessionPlan read(Path path) throws IOException {
    return TransportDocumentMapper.readDocument(
        TransportDocumentMapper.APPLICATION_MODEL_MAPPER, path, TestSessionPlan.class);
  }

  /** Writes this plan to {@code path}. */
  public void write(Path path) throws IOException {
    Files.writeString(
        path,
        TransportDocumentMapper.writeDocument(TransportDocumentMapper.APPLICATION_MODEL_MAPPER, this));
  }
}
