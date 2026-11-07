package com.clementguillot.quarkifier;

import static com.clementguillot.quarkifier.dev.PreparationPhaseLog.logPreparationPhase;

import com.clementguillot.quarkifier.dev.TestRuntimeSession;
import com.clementguillot.quarkifier.file.TabSeparatedManifestReader;
import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.StructuredTaskScope.Subtask;
import java.util.stream.Stream;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Prepares the TEST application model and the argument file of a Bazel test action's JVM ({@link
 * TestRuntimeSession}).
 */
@Command(
    name = "test-runtime",
    description = "Prepare the TEST application model and the arguments of a test action's JVM.",
    mixinStandardHelpOptions = true)
public final class TestRuntimeCommand implements Callable<Integer> {

  @Option(
      names = "--runtime-dir",
      required = true,
      description = "The directory the model and the project are written into.")
  private Path runtimeDirectory;

  @Option(
      names = "--application-model",
      required = true,
      description = "This action's validated TEST quarkus-bazel-model-v1 JSON.")
  private Path applicationModel;

  @Option(
      names = "--artifact-paths-file",
      required = true,
      description = "Tab-separated <model path>\t<path in this action's runfiles> lines.")
  private Path artifactPathsFile;

  @Option(
      names = "--action-runfiles",
      required = true,
      description = "This action's runfiles directory.")
  private Path actionRunfiles;

  @Option(
      names = "--runtime-runfiles",
      required = true,
      description =
          "This action's runfiles where the test JVM reads them: mounted at the same path in every"
              + " action.")
  private Path runtimeRunfiles;

  @Option(
      names = "--runtime-workspace",
      required = true,
      description = "The workspace's directory in --runtime-runfiles.")
  private Path runtimeWorkspace;

  @Option(
      names = "--class-path-file",
      required = true,
      description =
          "The test's runtime class path: runfiles paths relative to the workspace, ':'-separated.")
  private Path classPathFile;

  @Option(
      names = "--test-classes-dir",
      required = true,
      description = "The suite's merged test classes directory, in --runtime-runfiles.")
  private Path testClassesDirectory;

  @Option(
      names = "--test-jvm-entry-point-jar",
      required = true,
      description = "The test JVM's entry point jar, in --runtime-runfiles.")
  private Path testJvmEntryPointJar;

  @Option(
      names = "--java-arguments-output",
      required = true,
      description = "Where the test JVM's argument file is written.")
  private Path javaArgumentsOutput;

  @Override
  public Integer call() throws Exception {
    logPreparationPhase("reading the action's inputs");
    Map<String, Path> artifactPaths;
    List<String> classPath;
    // Each of the action's inputs is read on a virtual thread of its own.
    try (var actionInputReads = StructuredTaskScope.open()) {
      Subtask<Map<String, Path>> artifactPathsRead =
          actionInputReads.fork(() -> readArtifactPaths(artifactPathsFile));
      Subtask<List<String>> classPathRead =
          actionInputReads.fork(() -> readClassPath(classPathFile));
      VirtualThreadFileOperations.joinFileOperations(actionInputReads);
      artifactPaths = artifactPathsRead.get();
      classPath = classPathRead.get();
    }
    TestRuntimeSession.prepare(
        new TestRuntimeSession.ActionInputs(
            runtimeDirectory,
            applicationModel,
            artifactPaths,
            actionRunfiles,
            runtimeRunfiles,
            runtimeWorkspace,
            classPath,
            testClassesDirectory,
            testJvmEntryPointJar),
        javaArgumentsOutput);
    logPreparationPhase("application model and test JVM arguments written");
    return 0;
  }

  /** The class path file's entries, in order. */
  private static List<String> readClassPath(Path file) throws IOException {
    try (Stream<String> entries =
        Stream.of(Files.readString(file, StandardCharsets.UTF_8).strip().split(":"))) {
      return entries.filter(entry -> !entry.isEmpty()).toList();
    }
  }

  /** The {@code <model path>\t<path in this action's runfiles>} entries; a later one replaces. */
  private static Map<String, Path> readArtifactPaths(Path file) throws IOException {
    var values = new HashMap<String, Path>();
    for (Map.Entry<String, String> entry : TabSeparatedManifestReader.readEntries(file)) {
      values.put(entry.getKey(), Path.of(entry.getValue()));
    }
    return Map.copyOf(values);
  }
}
