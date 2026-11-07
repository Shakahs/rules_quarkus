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
 * Prepares the Quarkus test-mode session a Bazel test action's JVM runs, and the jar that JVM
 * starts from ({@link TestRuntimeSession}).
 */
@Command(
    name = "test-runtime",
    description = "Prepare the Quarkus test-mode session and runtime jar of a test action's JVM.",
    mixinStandardHelpOptions = true)
public final class TestRuntimeCommand implements Callable<Integer> {

  @Option(
      names = "--runtime-dir",
      required = true,
      description = "The directory the session and the runtime jar are written into.")
  private Path runtimeDirectory;

  @Option(
      names = "--application-model",
      required = true,
      description = "This action's validated TEST quarkus-bazel-model-v1 JSON.")
  private Path applicationModel;

  @Option(
      names = "--test-classes",
      required = true,
      split = ",",
      description = "The fully qualified names of the classes the session's tests are drawn from.")
  private List<String> testClasses;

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

  @Option(names = "--app-name", required = true, description = "The application's display name.")
  private String applicationName;

  @Option(
      names = "--build-properties-file",
      description = "UTF-8 .properties file of the declared test build properties.")
  private Path buildPropertiesFile;

  @Option(
      names = "--core-deployment-class-path-file",
      required = true,
      description =
          "The runfiles path of each core deployment jar, one per line, in class path order.")
  private Path coreDeploymentClassPathFile;

  @Option(
      names = "--test-classes-dir",
      required = true,
      description =
          "The directory the test JVM reads the tests' classes from, which each action mounts with"
              + " its own test target's classes.")
  private Path testClassesDirectory;

  @Option(
      names = "--request-output",
      required = true,
      description = "Where the request properties naming the session are written.")
  private Path requestOutput;

  @Option(
      names = "--runtime-jar-output",
      required = true,
      description = "Where the jar the test JVM starts from is written.")
  private Path runtimeJarOutput;

  @Option(
      names = "--test-mode-runtime-jar",
      required = true,
      description = "The test-mode runtime's jar, in --runtime-runfiles.")
  private Path testModeRuntimeJar;

  @Option(
      names = "--test-mode-runtime-main-class",
      required = true,
      description = "The test-mode runtime's main class.")
  private String testModeRuntimeMainClass;

  @Override
  public Integer call() throws Exception {
    logPreparationPhase("reading the action's inputs");
    Map<String, Path> artifactPaths;
    Map<String, String> buildProperties;
    List<Path> coreDeploymentClassPath;
    // Each of the action's inputs is read on a virtual thread of its own.
    try (var actionInputReads = StructuredTaskScope.open()) {
      Subtask<Map<String, Path>> artifactPathsRead =
          actionInputReads.fork(() -> readArtifactPaths(artifactPathsFile));
      Subtask<Map<String, String>> buildPropertiesRead =
          actionInputReads.fork(() -> BuildProperties.load(buildPropertiesFile));
      Subtask<List<Path>> coreDeploymentClassPathRead =
          actionInputReads.fork(() -> readCoreDeploymentClassPath(coreDeploymentClassPathFile));
      VirtualThreadFileOperations.joinFileOperations(actionInputReads);
      artifactPaths = artifactPathsRead.get();
      buildProperties = buildPropertiesRead.get();
      coreDeploymentClassPath = coreDeploymentClassPathRead.get();
    }
    TestRuntimeSession.prepare(
        new TestRuntimeSession.ActionInputs(
            runtimeDirectory,
            applicationModel,
            testClasses,
            artifactPaths,
            actionRunfiles,
            runtimeRunfiles,
            applicationName,
            buildProperties,
            coreDeploymentClassPath,
            testClassesDirectory),
        requestOutput,
        new TestRuntimeSession.RuntimeJarOutput(
            testModeRuntimeJar, testModeRuntimeMainClass, runtimeJarOutput));
    logPreparationPhase("session and runtime jar written");
    return 0;
  }

  /** The core deployment jars, each runfiles path resolved where the test JVM reads it. */
  private List<Path> readCoreDeploymentClassPath(Path file) throws IOException {
    try (Stream<String> jars = Files.lines(file, StandardCharsets.UTF_8)) {
      return jars.filter(jar -> !jar.isEmpty()).map(runtimeRunfiles::resolve).toList();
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
