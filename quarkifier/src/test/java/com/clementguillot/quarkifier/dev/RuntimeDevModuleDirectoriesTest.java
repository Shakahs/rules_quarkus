package com.clementguillot.quarkifier.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.clementguillot.quarkifier.model.transport.DevModuleDeclaration;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RuntimeDevModuleDirectoriesTest {

  private static final Path ACTION_RUNFILES = Path.of("/workspace/test.runfiles");
  private static final Path RUNTIME_RUNFILES = Path.of("/tmp/rules-quarkus/runfiles");

  @Test
  void resolveDevModulesWhereTheTestJvmReadsTheActionRunfiles() throws IOException {
    Map<String, Path> directories =
        TestRuntimeSession.runtimeDevModuleDirectories(
            List.of(
                new DevModuleDeclaration("bazel-out/bin/web/app_classes", "000-app"),
                new DevModuleDeclaration("bazel-out/bin/web/exports_classes", "001-exports")),
            Map.of(
                "bazel-out/bin/web/app_classes", ACTION_RUNFILES.resolve("_main/web/app_classes"),
                "bazel-out/bin/web/exports_classes",
                    ACTION_RUNFILES.resolve("_main/../_main/web/exports_classes")),
            ACTION_RUNFILES,
            RUNTIME_RUNFILES);

    assertEquals(
        Map.of(
            "bazel-out/bin/web/app_classes", RUNTIME_RUNFILES.resolve("_main/web/app_classes"),
            "bazel-out/bin/web/exports_classes",
                RUNTIME_RUNFILES.resolve("_main/web/exports_classes")),
        directories);
  }

  @Test
  void rejectDevModuleOutsideTheActionRunfiles() {
    assertThrows(
        IOException.class,
        () ->
            TestRuntimeSession.runtimeDevModuleDirectories(
                List.of(new DevModuleDeclaration("bazel-out/bin/web/app_classes", "000-app")),
                Map.of("bazel-out/bin/web/app_classes", Path.of("/elsewhere/app_classes")),
                ACTION_RUNFILES,
                RUNTIME_RUNFILES));
  }
}
