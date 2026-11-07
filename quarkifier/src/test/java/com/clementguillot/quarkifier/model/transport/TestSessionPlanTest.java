package com.clementguillot.quarkifier.model.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestSessionPlanTest {

  @TempDir Path temp;

  @Test
  void readBackTheWrittenStructureAndModulesInSessionOrder() throws Exception {
    var plan =
        new TestSessionPlan(
            "structure-digest",
            List.of(
                new DevModuleDeclaration("bazel-out/app", "000-app"),
                new DevModuleDeclaration("bazel-out/tests", "test-classes")));
    Path file = temp.resolve("test-session-plan.json");

    plan.write(file);

    assertEquals(plan, TestSessionPlan.read(file));
  }

  @Test
  void rejectAModuleWithoutAName() throws Exception {
    Path file =
        Files.writeString(
            temp.resolve("test-session-plan.json"),
            "{\"structure\":\"s\",\"modules\":[{\"modelPath\":\"bazel-out/app\"}]}");

    assertThrows(IllegalArgumentException.class, () -> TestSessionPlan.read(file));
  }
}
