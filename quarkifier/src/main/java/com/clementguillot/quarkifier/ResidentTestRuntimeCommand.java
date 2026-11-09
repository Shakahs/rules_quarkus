package com.clementguillot.quarkifier;

import static com.clementguillot.quarkifier.dev.PreparationPhaseLog.logPreparationPhase;

import com.clementguillot.quarkifier.dev.DevSession;
import com.clementguillot.quarkifier.dev.ResidentTestRuntimeSession;
import com.clementguillot.quarkifier.file.TabSeparatedManifestReader;
import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import com.clementguillot.quarkifier.model.transport.TestSessionPlan;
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
import java.util.function.Function;
import java.util.stream.Stream;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Prepares a Bazel test action's request to the guest's resident Quarkus test-mode runtime ({@link
 * ResidentTestRuntimeSession}), and, for the action that starts the runtime, the jar its JVM runs.
 */
@Command(
    name = "resident-test-runtime",
    description = "Prepare a test action's request to the resident Quarkus test-mode runtime.",
    mixinStandardHelpOptions = true)
public final class ResidentTestRuntimeCommand implements Callable<Integer> {

  @Option(names = "--runtime-dir", required = true, description = "The runtime's directory.")
  private Path runtimeDirectory;

  @Option(
      names = "--application-model",
      required = true,
      description = "This action's validated TEST quarkus-bazel-model-v1 JSON.")
  private Path applicationModel;

  @Option(
      names = "--session-plan",
      required = true,
      description = "The session's structure identity and dev modules, from model assembly.")
  private Path sessionPlanFile;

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

  @Option(names = "--augmentation-runfiles", description = "Mounted compressed augmentation inputs.")
  private Path augmentationRunfiles;

  @Option(
      names = "--runtime-runfiles",
      required = true,
      description = "The runfiles the runtime staged when it started.")
  private Path runtimeRunfiles;

  @Option(names = "--app-name", required = true, description = "The application's display name.")
  private String applicationName;

  @Option(
      names = "--build-properties-file",
      description = "UTF-8 .properties file of the declared test build properties.")
  private Path buildPropertiesFile;

  @Option(
      names = "--request-output",
      required = true,
      description = "Where the runtime request properties are written.")
  private Path requestOutput;

  @Option(
      names = "--runtime-jar-output",
      description = "Where the runtime JVM's jar is written, for the action starting the runtime.")
  private Path runtimeJarOutput;

  @Option(
      names = "--runtime-class-path-file",
      description =
          "The runfiles path of each jar of the runtime's system class path, one per line, in class"
              + " path order.")
  private Path runtimeClassPathFile;

  @Option(
      names = "--synchronize-runtime-runfiles",
      required = true,
      description = "The runfiles path and digest of every file --runtime-runfiles must hold.")
  private Path stagedFileDigestsFile;

  @Option(names = "--worker-jar", description = "The guest test worker jar, staged.")
  private Path workerJar;

  @Option(names = "--worker-main-class", description = "The guest test worker's main class.")
  private String workerMainClass;

  @Option(
      names = "--dev-module-digests",
      description =
          "Tab-separated <model path>/<path in the module>\\t<digest> lines of the dev module files.")
  private Path devModuleDigestsFile;

  @Override
  public Integer call() throws Exception {
    logPreparationPhase("reading the action's inputs");
    if (runtimeJarOutput != null
        && (runtimeClassPathFile == null || workerJar == null || workerMainClass == null)) {
      throw new IllegalArgumentException(
          "--runtime-jar-output requires --runtime-class-path-file, --worker-jar and"
              + " --worker-main-class");
    }
    TestSessionPlan sessionPlan;
    Map<String, Path> artifactPaths;
    Map<String, String> buildProperties;
    Map<String, String> moduleFileDigests;
    List<Path> runtimeClassPath;
    // Each of the action's inputs is read on a virtual thread of its own.
    try (var actionInputReads = StructuredTaskScope.open()) {
      Subtask<TestSessionPlan> sessionPlanRead =
          actionInputReads.fork(() -> TestSessionPlan.read(sessionPlanFile));
      Subtask<Map<String, Path>> artifactPathsRead =
          actionInputReads.fork(() -> readArtifactPaths(artifactPathsFile));
      Subtask<Map<String, String>> buildPropertiesRead =
          actionInputReads.fork(() -> BuildProperties.load(buildPropertiesFile));
      Subtask<Map<String, String>> moduleFileDigestsRead =
          actionInputReads.fork(() -> readModuleFileDigests(devModuleDigestsFile));
      Subtask<List<Path>> runtimeClassPathRead =
          runtimeJarOutput == null
              ? null
              : actionInputReads.fork(() -> readRuntimeClassPath(runtimeClassPathFile));
      VirtualThreadFileOperations.joinFileOperations(actionInputReads);
      sessionPlan = sessionPlanRead.get();
      artifactPaths = artifactPathsRead.get();
      buildProperties = buildPropertiesRead.get();
      moduleFileDigests = moduleFileDigestsRead.get();
      runtimeClassPath = runtimeClassPathRead == null ? null : runtimeClassPathRead.get();
    }
    // The session's dev modules are staged with the runtime's other files, and the session links
    // their staged copies.
    ResidentTestRuntimeSession.StagedDevModules devModules =
        ResidentTestRuntimeSession.stagedDevModules(
            sessionPlan, artifactPaths, moduleFileDigests, actionRunfiles);
    logPreparationPhase("synchronizing the runtime's runfiles");
    ResidentTestRuntimeSession.synchronizeRuntimeRunfiles(
        stagedFileDigestsFile, devModules, actionRunfiles, runtimeRunfiles, augmentationRunfiles);
    logPreparationPhase("synchronized the runtime's runfiles");
    List<DevSession.Module> modules =
        DevSession.resolveModules(
            sessionPlan.modules(), devModules.stagedDirectories(runtimeRunfiles));
    var inputs =
        new ResidentTestRuntimeSession.ActionInputs(
            runtimeDirectory,
            applicationModel,
            sessionPlan,
            artifactPaths,
            actionRunfiles,
            runtimeRunfiles,
            applicationName,
            buildProperties,
            moduleFileDigests);
    ResidentTestRuntimeSession.RuntimeJarOutput runtimeJar =
        runtimeJarOutput == null
            ? null
            : new ResidentTestRuntimeSession.RuntimeJarOutput(
                runtimeClassPath, workerJar, workerMainClass, runtimeJarOutput);
    ResidentTestRuntimeSession.prepare(inputs, modules, requestOutput, runtimeJar);
    logPreparationPhase("request written");
    return 0;
  }

  /** The runtime's system class path, each runfiles path resolved in the runtime's runfiles. */
  private List<Path> readRuntimeClassPath(Path file) throws IOException {
    try (Stream<String> jars = Files.lines(file, StandardCharsets.UTF_8)) {
      return jars.filter(jar -> !jar.isEmpty()).map(runtimeRunfiles::resolve).toList();
    }
  }

  /** The dev module files' digests model assembly recorded, or none without the file. */
  private static Map<String, String> readModuleFileDigests(Path file) throws IOException {
    return file == null ? Map.of() : readTabSeparatedEntries(file, digest -> digest);
  }

  private static Map<String, Path> readArtifactPaths(Path file) throws IOException {
    return readTabSeparatedEntries(file, Path::of);
  }

  /** The {@code <key>\t<value>} entries of {@code file}; a later entry replaces an earlier one. */
  private static <V> Map<String, V> readTabSeparatedEntries(
      Path file, Function<String, V> parseValue) throws IOException {
    var values = new HashMap<String, V>();
    for (Map.Entry<String, String> entry : TabSeparatedManifestReader.readEntries(file)) {
      values.put(entry.getKey(), parseValue.apply(entry.getValue()));
    }
    return Map.copyOf(values);
  }
}
