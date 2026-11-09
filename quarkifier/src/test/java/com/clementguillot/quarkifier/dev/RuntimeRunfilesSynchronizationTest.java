package com.clementguillot.quarkifier.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.clementguillot.quarkifier.model.transport.DevModuleDeclaration;
import com.clementguillot.quarkifier.model.transport.TestSessionPlan;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeRunfilesSynchronizationTest {

  @TempDir Path temp;

  @Test
  void stagePackedArtifactsAndOrdinaryRunfilesWithoutRecopyingUnchangedFiles() throws IOException {
    Path actionRunfiles = Files.createDirectories(temp.resolve("action.runfiles"));
    Path packedRunfiles = Files.createDirectories(temp.resolve("packed.runfiles"));
    Path runtimeRunfiles = temp.resolve("runtime.runfiles");
    Files.createDirectories(actionRunfiles.resolve("jdk/bin"));
    Files.writeString(actionRunfiles.resolve("jdk/bin/java"), "jdk");
    Files.createDirectories(packedRunfiles.resolve("maven"));
    Files.writeString(packedRunfiles.resolve("maven/application.jar"), "packed jar");
    Path digests = Files.write(temp.resolve("digests.txt"), List.of(
        "jdk/bin/java\tjava-digest/3",
        "maven/application.jar\tjar-digest/10"));

    ResidentTestRuntimeSession.synchronizeRuntimeRunfiles(
        digests, NO_DEV_MODULES, actionRunfiles, runtimeRunfiles, packedRunfiles);
    Path stagedJar = runtimeRunfiles.resolve("maven/application.jar");
    Object stagedJarIdentity = fileKey(stagedJar);
    assertEquals("packed jar", Files.readString(stagedJar));
    assertEquals("jdk", Files.readString(runtimeRunfiles.resolve("jdk/bin/java")));
    assertFalse(Files.exists(actionRunfiles.resolve("maven/application.jar")));

    ResidentTestRuntimeSession.synchronizeRuntimeRunfiles(
        digests, NO_DEV_MODULES, actionRunfiles, runtimeRunfiles, packedRunfiles);
    assertEquals(stagedJarIdentity, fileKey(stagedJar));
  }

  @Test
  void copyOnlyChangedFilesAndDeleteFilesNoLongerStaged() throws IOException {
    Path actionRunfiles = temp.resolve("action.runfiles");
    Path runtimeRunfiles = temp.resolve("runtime-runfiles");
    Files.createDirectories(actionRunfiles.resolve("jdk/lib"));
    Files.createDirectories(actionRunfiles.resolve("maven"));
    Files.writeString(actionRunfiles.resolve("jdk/lib/modules"), "jdk");
    Files.writeString(actionRunfiles.resolve("maven/library-1.jar"), "library 1");
    Files.writeString(actionRunfiles.resolve("maven/removed.jar"), "removed");
    Path firstDigests =
        Files.write(
            temp.resolve("first-digests.txt"),
            List.of(
                "jdk/lib/modules\tjdk-digest/3",
                "maven/library-1.jar\tlibrary-digest/9",
                "maven/removed.jar\tremoved-digest/7"));

    ResidentTestRuntimeSession.synchronizeRuntimeRunfiles(
        firstDigests, NO_DEV_MODULES, actionRunfiles, runtimeRunfiles);
    Object stagedJdk = fileKey(runtimeRunfiles.resolve("jdk/lib/modules"));
    assertEquals("library 1", Files.readString(runtimeRunfiles.resolve("maven/library-1.jar")));

    // The JDK's digest is unchanged: even a different file in the action is not copied.
    Files.writeString(actionRunfiles.resolve("jdk/lib/modules"), "unread");
    Files.writeString(actionRunfiles.resolve("maven/library-1.jar"), "library 2");
    Path secondDigests =
        Files.write(
            temp.resolve("second-digests.txt"),
            List.of("jdk/lib/modules\tjdk-digest/3", "maven/library-1.jar\tchanged-digest/9"));

    ResidentTestRuntimeSession.synchronizeRuntimeRunfiles(
        secondDigests, NO_DEV_MODULES, actionRunfiles, runtimeRunfiles);

    assertEquals(stagedJdk, fileKey(runtimeRunfiles.resolve("jdk/lib/modules")));
    assertEquals("jdk", Files.readString(runtimeRunfiles.resolve("jdk/lib/modules")));
    assertEquals("library 2", Files.readString(runtimeRunfiles.resolve("maven/library-1.jar")));
    assertFalse(Files.exists(runtimeRunfiles.resolve("maven/removed.jar")));
    assertEquals(
        Files.readAllLines(secondDigests),
        Files.readAllLines(runtimeRunfiles.resolve(ResidentTestRuntimeSession.STAGED_FILE_DIGESTS)));
  }

  @Test
  void copyEveryFileWhenNoSynchronizationFinishedBefore() throws IOException {
    Path actionRunfiles = temp.resolve("action.runfiles");
    Path runtimeRunfiles = temp.resolve("runtime-runfiles");
    Files.createDirectories(actionRunfiles.resolve("jdk/bin"));
    Files.writeString(actionRunfiles.resolve("jdk/bin/java"), "java");
    Files.createDirectories(runtimeRunfiles.resolve("jdk/bin"));
    Files.writeString(runtimeRunfiles.resolve("jdk/bin/java"), "partly written");
    Path digests = Files.write(temp.resolve("digests.txt"), List.of("jdk/bin/java\tjava-digest/4"));

    ResidentTestRuntimeSession.synchronizeRuntimeRunfiles(
        digests, NO_DEV_MODULES, actionRunfiles, runtimeRunfiles);

    assertEquals("java", Files.readString(runtimeRunfiles.resolve("jdk/bin/java")));
    assertTrue(Files.isRegularFile(runtimeRunfiles.resolve(ResidentTestRuntimeSession.STAGED_FILE_DIGESTS)));
  }

  @Test
  void stageDevModuleFilesBelowTheirRunfilesDirectoriesCopyingOnlyChangedOnes() throws Exception {
    Path actionRunfiles = temp.resolve("action.runfiles");
    Path runtimeRunfiles = temp.resolve("runtime-runfiles");
    Path classes = Files.createDirectories(actionRunfiles.resolve("_main/web/app_classes/my"));
    Files.writeString(classes.resolve("Kept.class"), "kept");
    Files.writeString(classes.resolve("Changed.class"), "first");
    Files.createDirectories(actionRunfiles.resolve("_main/web/exports_classes"));
    Path noOtherFiles = Files.write(temp.resolve("digests.txt"), List.of());
    var plan =
        new TestSessionPlan(
            "structure",
            List.of(
                new DevModuleDeclaration("bazel-out/bin/web/app_classes", "000-app"),
                new DevModuleDeclaration("bazel-out/bin/web/exports_classes", "001-exports")));
    var artifactPaths =
        Map.of(
            "bazel-out/bin/web/app_classes", actionRunfiles.resolve("_main/web/app_classes"),
            "bazel-out/bin/web/exports_classes",
                actionRunfiles.resolve("_main/../_main/web/exports_classes"));

    ResidentTestRuntimeSession.synchronizeRuntimeRunfiles(
        noOtherFiles,
        ResidentTestRuntimeSession.stagedDevModules(
            plan,
            artifactPaths,
            Map.of(
                "bazel-out/bin/web/app_classes/my/Kept.class", "kept/4",
                "bazel-out/bin/web/app_classes/my/Changed.class", "first/5"),
            actionRunfiles),
        actionRunfiles,
        runtimeRunfiles);
    Path stagedKept = runtimeRunfiles.resolve("_main/web/app_classes/my/Kept.class");
    Object keptFile = fileKey(stagedKept);
    Files.writeString(classes.resolve("Changed.class"), "second");
    ResidentTestRuntimeSession.StagedDevModules secondAction =
        ResidentTestRuntimeSession.stagedDevModules(
            plan,
            artifactPaths,
            Map.of(
                "bazel-out/bin/web/app_classes/my/Kept.class", "kept/4",
                "bazel-out/bin/web/app_classes/my/Changed.class", "second/6"),
            actionRunfiles);
    ResidentTestRuntimeSession.synchronizeRuntimeRunfiles(
        noOtherFiles, secondAction, actionRunfiles, runtimeRunfiles);

    assertEquals(keptFile, fileKey(stagedKept));
    assertEquals(
        "second",
        Files.readString(runtimeRunfiles.resolve("_main/web/app_classes/my/Changed.class")));
    assertTrue(Files.isDirectory(runtimeRunfiles.resolve("_main/web/exports_classes")));
    assertEquals(
        Map.of(
            "bazel-out/bin/web/app_classes", runtimeRunfiles.resolve("_main/web/app_classes"),
            "bazel-out/bin/web/exports_classes",
                runtimeRunfiles.resolve("_main/web/exports_classes")),
        secondAction.stagedDirectories(runtimeRunfiles));
  }

  private static final ResidentTestRuntimeSession.StagedDevModules NO_DEV_MODULES =
      new ResidentTestRuntimeSession.StagedDevModules(Map.of(), Map.of());

  private static Object fileKey(Path file) throws IOException {
    return Files.readAttributes(file, BasicFileAttributes.class).fileKey();
  }
}
