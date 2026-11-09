package com.clementguillot.quarkifier;

import com.clementguillot.quarkifier.model.transport.BazelApplicationModel;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelAssembler;
import com.clementguillot.quarkifier.dev.DevModeLauncher;
import com.clementguillot.quarkifier.dev.DevSession;
import com.clementguillot.quarkifier.dev.ResidentTestRuntimeSession;
import com.clementguillot.quarkifier.file.TabSeparatedManifestReader;
import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import com.clementguillot.quarkifier.model.ExplicitApplicationModelBuilder;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelException;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelWriter;
import com.clementguillot.quarkifier.model.transport.BazelModelInputReader;
import com.clementguillot.quarkifier.model.transport.BazelModelInputs.TargetFragment;
import com.clementguillot.quarkifier.model.transport.DevModuleDeclaration;
import com.clementguillot.quarkifier.model.transport.TestSessionPlan;
import com.google.devtools.build.lib.worker.WorkerProtocol.Input;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.StructuredTaskScope.Subtask;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/** Hermetic command that assembles the Bazel-owned application-model transport. */
@Command(
    name = "assemble-model",
    description = "Assemble and validate the explicit Bazel application model.",
    mixinStandardHelpOptions = true)
@SuppressWarnings({"PMD.ExcessiveImports", "PMD.TooManyFields"})
public final class AssembleModelCommand implements Callable<Integer> {

  @Option(names = "--roots", required = true, description = "Application roots JSON file.")
  private Path roots;

  @Option(
      names = "--target-fragments-file",
      required = true,
      description = "Newline-delimited target fragment paths.")
  private Path targetFragmentsFile;

  @Option(
      names = "--runtime-catalog",
      required = true,
      description = "Runtime resolver catalog JSON file.")
  private Path runtimeCatalog;

  @Option(
      names = "--conditional-catalog",
      required = true,
      description = "Conditional candidate resolver catalog JSON file.")
  private Path conditionalCatalog;

  @Option(
      names = "--deployment-catalog",
      required = true,
      description = "Deployment resolver catalog JSON file.")
  private Path deploymentCatalog;

  @Option(
      names = "--platform-catalog",
      required = true,
      description = "Platform BOM and properties catalog JSON file.")
  private Path platformCatalog;

  @Option(
      names = "--deployment-paths-file",
      required = true,
      description = "Tab-delimited deployment repoPath/action-path manifest.")
  private Path deploymentPathsFile;

  @Option(
      names = "--conditional-paths-file",
      required = true,
      description = "Tab-delimited conditional repoPath/action-path manifest.")
  private Path conditionalPathsFile;

  @Option(
      names = "--platform-property-paths-file",
      required = true,
      description = "Tab-delimited platform property repoPath/action-path manifest.")
  private Path platformPropertyPathsFile;

  @Option(
      names = "--runtime-classpath-paths-file",
      required = true,
      description = "Newline-delimited resolved runtime classpath paths.")
  private Path runtimeClasspathPathsFile;

  @Option(
      names = "--deployment-classpath-paths-file",
      required = true,
      description = "Newline-delimited resolved deployment classpath paths.")
  private Path deploymentClasspathPathsFile;

  @Option(
      names = "--model-private-targets-file",
      required = true,
      description =
          "Newline-delimited Bazel targets used to compile/launch tests but omitted from the"
              + " model.")
  private Path modelPrivateTargetsFile;

  @Option(
      names = "--local-deployments-file",
      required = true,
      description = "Tab-delimited local deployment coordinate/target-id manifest.")
  private Path localDeploymentsFile;

  @Option(
      names = "--local-runtime-aliases-file",
      required = true,
      description = "Tab-delimited raw-runtime/packaged-runtime target aliases.")
  private Path localRuntimeAliasesFile;

  @Option(names = "--quarkus-version", required = true)
  private String quarkusVersion;

  @Option(names = "--mode", required = true)
  private String mode;

  @Option(names = "--application-name")
  private String applicationName;

  @Option(names = "--application-version")
  private String applicationVersion;

  @Option(names = "--producer-version", required = true)
  private String producerVersion;

  @Option(
      names = "--test-application",
      description =
          "Target id of the application under test, when the roots are the tests of several test"
              + " targets at once (TEST mode only).")
  private String testApplication;

  @Option(names = "--output", required = true)
  private Path output;

  @Option(names = "--runtime-key-output", description = "Runtime key from Bazel worker input digests.")
  private Path runtimeKeyOutput;

  @Option(
      names = "--runtime-key-inputs",
      description =
          "The runtime key's own path mappings: the runtime JVM's configuration, JDK and worker"
              + " jar.")
  private Path runtimeKeyInputs;

  @Option(
      names = "--runtime-core-deployment-classpath",
      description = "The core deployment jars' path mappings, in class path order.")
  private Path runtimeCoreDeploymentClasspath;

  @Option(
      names = "--runtime-staged-inputs",
      description = "The path mappings of the runtime's staged files that are no model artifact.")
  private Path runtimeStagedInputs;

  @Option(names = "--runtime-model-inputs", description = "Model artifact path mappings.")
  private Path runtimeModelInputs;

  @Option(
      names = "--runtime-staged-file-digests-output",
      description = "The runfiles path and digest of every file the runtime reads from its runfiles.")
  private Path runtimeStagedFileDigestsOutput;

  @Option(
      names = "--dev-module-digests-output",
      description = "The content digest of every dev module file, from Bazel's input digests.")
  private Path devModuleDigestsOutput;

  @Option(
      names = "--workspace-name",
      description =
          "The main repository's runfiles directory name, for --runtime-staged-file-digests-output.")
  private String workspaceName;

  @Option(
      names = "--runtime-class-path-output",
      description =
          "Where the runfiles path of each jar of the runtime's system class path is written, in"
              + " class path order.")
  private Path runtimeClassPathOutput;

  @Option(
      names = "--test-session-plan-output",
      description =
          "Where the test-mode session's structure identity and dev modules are written"
              + " (TestSessionPlan).")
  private Path testSessionPlanOutput;

  @Option(
      names = "--test-classes",
      split = ",",
      description = "The fully qualified names of the classes the test action runs.")
  private List<String> testClasses = List.of();

  private List<Input> inputDigests = List.of();

  public void setInputDigests(List<Input> inputs) {
    inputDigests = List.copyOf(inputs);
  }

  @Override
  public Integer call() throws IOException {
    BazelApplicationModel.Mode parsedMode;
    try {
      parsedMode = BazelApplicationModel.Mode.valueOf(mode.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException exception) {
      throw new BazelApplicationModelException("Unsupported model mode '" + mode + "'", exception);
    }
    if (runtimeKeyOutput != null
        && (runtimeKeyInputs == null
            || runtimeCoreDeploymentClasspath == null
            || runtimeStagedInputs == null
            || runtimeModelInputs == null
            || runtimeStagedFileDigestsOutput == null
            || workspaceName == null
            || workspaceName.isBlank())) {
      throw new IOException(
          "--runtime-key-output requires --runtime-key-inputs,"
              + " --runtime-core-deployment-classpath, --runtime-staged-inputs,"
              + " --runtime-model-inputs, --runtime-staged-file-digests-output and"
              + " --workspace-name");
    }
    if ((testSessionPlanOutput != null) != (runtimeKeyOutput != null)
        || (runtimeClassPathOutput != null) != (runtimeKeyOutput != null)) {
      throw new IOException(
          "--test-session-plan-output, --runtime-class-path-output and --runtime-key-output are"
              + " given together");
    }
    if (testSessionPlanOutput != null && testClasses.isEmpty()) {
      throw new IOException("--test-session-plan-output requires --test-classes");
    }
    BazelApplicationModel model;
    RuntimeKeyManifests runtimeKeyManifests = null;
    // Every input is read on a virtual thread of its own, each target fragment among them.
    try (var inputReads = StructuredTaskScope.open()) {
      var rootsRead = inputReads.fork(() -> BazelModelInputReader.readRoots(roots));
      var fragmentsRead = inputReads.fork(() -> readTargetFragments(targetFragmentsFile));
      var runtimeCatalogRead =
          inputReads.fork(() -> BazelModelInputReader.readRuntimeCatalog(runtimeCatalog));
      var conditionalCatalogRead =
          inputReads.fork(() -> BazelModelInputReader.readConditionalCatalog(conditionalCatalog));
      var deploymentCatalogRead =
          inputReads.fork(() -> BazelModelInputReader.readDeploymentCatalog(deploymentCatalog));
      var platformCatalogRead =
          inputReads.fork(() -> BazelModelInputReader.readPlatformCatalog(platformCatalog));
      var localDeploymentsRead =
          inputReads.fork(() -> readMappings(localDeploymentsFile, "local deployment coordinate"));
      var localRuntimeAliasesRead =
          inputReads.fork(() -> readMappings(localRuntimeAliasesFile, "raw local runtime target"));
      var conditionalPathsRead =
          inputReads.fork(() -> readMappings(conditionalPathsFile, "conditional repoPath"));
      var deploymentPathsRead =
          inputReads.fork(() -> readMappings(deploymentPathsFile, "deployment repoPath"));
      var platformPropertyPathsRead =
          inputReads.fork(
              () -> readMappings(platformPropertyPathsFile, "platform properties repoPath"));
      var runtimeClasspathPathsRead =
          inputReads.fork(() -> readManifestLines(runtimeClasspathPathsFile));
      var deploymentClasspathPathsRead =
          inputReads.fork(() -> readManifestLines(deploymentClasspathPathsFile));
      var modelPrivateTargetsRead =
          inputReads.fork(() -> readManifestLines(modelPrivateTargetsFile));
      var runtimeKeyInputsRead =
          runtimeKeyOutput == null
              ? null
              : inputReads.fork(() -> readMappings(runtimeKeyInputs, "runtime key input"));
      var coreDeploymentClasspathRead =
          runtimeKeyOutput == null
              ? null
              : inputReads.fork(
                  () -> readMappings(runtimeCoreDeploymentClasspath, "core deployment jar"));
      var stagedInputsRead =
          runtimeKeyOutput == null
              ? null
              : inputReads.fork(() -> readMappings(runtimeStagedInputs, "staged runtime input"));
      var modelInputsRead =
          runtimeKeyOutput == null
              ? null
              : inputReads.fork(() -> readMappings(runtimeModelInputs, "model input"));
      VirtualThreadFileOperations.joinFileOperations(inputReads);
      model =
          BazelApplicationModelAssembler.assemble(
              new BazelApplicationModelAssembler.Inputs(
                  rootsRead.get(),
                  fragmentsRead.get(),
                  runtimeCatalogRead.get(),
                  conditionalCatalogRead.get(),
                  deploymentCatalogRead.get(),
                  platformCatalogRead.get(),
                  localDeploymentsRead.get(),
                  localRuntimeAliasesRead.get(),
                  conditionalPathsRead.get(),
                  deploymentPathsRead.get(),
                  platformPropertyPathsRead.get(),
                  Set.copyOf(runtimeClasspathPathsRead.get()),
                  Set.copyOf(deploymentClasspathPathsRead.get()),
                  Set.copyOf(modelPrivateTargetsRead.get()),
                  quarkusVersion,
                  parsedMode,
                  applicationName,
                  applicationVersion,
                  producerVersion,
                  testApplication));
      if (runtimeKeyOutput != null) {
        runtimeKeyManifests =
            new RuntimeKeyManifests(
                runtimeKeyInputsRead.get(),
                coreDeploymentClasspathRead.get(),
                stagedInputsRead.get(),
                modelInputsRead.get());
      }
    }
    RuntimeArtifacts runtimeArtifacts =
        runtimeKeyManifests == null ? null : runtimeArtifacts(model, runtimeKeyManifests);
    RuntimeKeyManifests keyManifests = runtimeKeyManifests;
    // The model and the runtime's files are written at once.
    try (var outputWrites = StructuredTaskScope.open()) {
      outputWrites.fork(
          () -> {
            BazelApplicationModelWriter.write(model, output);
            return null;
          });
      if (runtimeArtifacts != null) {
        outputWrites.fork(
            () -> {
              writeRuntimeFiles(model, keyManifests, runtimeArtifacts);
              return null;
            });
        if (devModuleDigestsOutput != null) {
          outputWrites.fork(
              () ->
                  Files.write(
                      devModuleDigestsOutput,
                      BazelRuntimeKey.moduleFileDigests(inputDigests, DevSession.modulePaths(model)),
                      StandardCharsets.UTF_8));
        }
      }
      VirtualThreadFileOperations.joinFileOperations(outputWrites);
    }
    return 0;
  }

  /**
   * The runtime key's path mappings, each {@code <runfiles short path>\t<F: or D:><exec path>}.
   *
   * @param keyInputs the runtime JVM's configuration, JDK and worker jar
   * @param coreDeploymentClasspath the core deployment jars, in class path order
   * @param stagedInputs the runtime's staged files that are no model artifact
   * @param modelInputs each model artifact's exec path to its {@code <short path>=<mapping>}
   */
  private record RuntimeKeyManifests(
      Map<String, String> keyInputs,
      Map<String, String> coreDeploymentClasspath,
      Map<String, String> stagedInputs,
      Map<String, String> modelInputs) {}

  /**
   * What the runtime reads from the model's artifacts.
   *
   * @param staged the mapping of every file the runtime stages, by its short path
   * @param applicationClasspath the model artifacts that are no dev module, in model order
   * @param coreDeploymentJars the core deployment jars, in class path order
   * @param mappingsByFile each model artifact's and core deployment jar's mapping, by its file
   */
  private record RuntimeArtifacts(
      Map<String, String> staged,
      List<Path> applicationClasspath,
      List<Path> coreDeploymentJars,
      Map<Path, Map.Entry<String, String>> mappingsByFile) {

    RuntimeArtifacts {
      staged = Map.copyOf(staged);
      applicationClasspath = List.copyOf(applicationClasspath);
      coreDeploymentJars = List.copyOf(coreDeploymentJars);
      mappingsByFile = Map.copyOf(mappingsByFile);
    }
  }

  /**
   * The resident test-mode runtime stages every model artifact that is not a dev module, and the
   * worker's own inputs; {@link #writeRuntimeFiles} adds the core deployment jars of its system
   * class path. Dev modules are each action's workspace class directories, which each action
   * synchronizes into the runtime's runfiles itself (ResidentTestRuntimeSession).
   */
  private static RuntimeArtifacts runtimeArtifacts(
      BazelApplicationModel model, RuntimeKeyManifests manifests) throws IOException {
    var staged = new HashMap<>(manifests.stagedInputs());
    Set<String> modulePaths = Set.copyOf(DevSession.modulePaths(model));
    var applicationClasspath = new ArrayList<Path>();
    var mappingsByFile = new HashMap<Path, Map.Entry<String, String>>();
    for (String path :
        model.nodes().stream().flatMap(node -> node.paths().stream()).distinct().toList()) {
      if (modulePaths.contains(path)) {
        continue;
      }
      String replacement = manifests.modelInputs().get(path);
      if (replacement == null) {
        throw new IOException("Missing runtime mapping for " + path);
      }
      String[] fields = replacement.split("=", 2);
      staged.putIfAbsent(fields[0], fields[1]);
      applicationClasspath.add(Path.of(path));
      mappingsByFile.putIfAbsent(absoluteFile(path), Map.entry(fields[0], fields[1]));
    }
    var coreDeploymentJars = new ArrayList<Path>();
    for (Map.Entry<String, String> jar : manifests.coreDeploymentClasspath().entrySet()) {
      String execPath = jar.getValue().substring(2);
      coreDeploymentJars.add(Path.of(execPath));
      mappingsByFile.putIfAbsent(absoluteFile(execPath), Map.entry(jar.getKey(), jar.getValue()));
    }
    return new RuntimeArtifacts(staged, applicationClasspath, coreDeploymentJars, mappingsByFile);
  }

  /**
   * Writes the runtime's files: its key, its system class path, its staged file digests and the
   * test action's session plan.
   *
   * <p>The runtime keeps its JVM, so the key covers what the JVM keeps: its JDK, its flags (the
   * configuration) and its system class path, the runtime jar's (ResidentTestRuntimeSession). The session
   * reads every other staged file, and a change to one starts a new session in the same JVM. The
   * runtime stages the jars of its system class path, and of the core deployment jars only those:
   * one the application's own copy replaces is never read.
   *
   * <p>The system class path is computed while the test targets' class files are looked for, and
   * the files are then written at once.
   */
  private void writeRuntimeFiles(
      BazelApplicationModel model, RuntimeKeyManifests manifests, RuntimeArtifacts artifacts)
      throws IOException {
    List<Map.Entry<String, String>> systemClassPath;
    BazelApplicationModel sessionModel;
    try (var runtimeInputs = StructuredTaskScope.open()) {
      Subtask<List<Map.Entry<String, String>>> systemClassPathComputation =
          runtimeInputs.fork(() -> systemClassPathMappings(model, artifacts));
      Subtask<BazelApplicationModel> testClassSelection =
          runtimeInputs.fork(() -> DevSession.selectTestClassOutputs(model, testClasses, Map.of()));
      VirtualThreadFileOperations.joinFileOperations(runtimeInputs);
      systemClassPath = systemClassPathComputation.get();
      sessionModel = testClassSelection.get();
    }
    var keyed = new HashMap<>(manifests.keyInputs());
    var staged = new HashMap<>(artifacts.staged());
    for (Map.Entry<String, String> jar : systemClassPath) {
      keyed.putIfAbsent(jar.getKey(), jar.getValue());
      staged.putIfAbsent(jar.getKey(), jar.getValue());
    }
    try (var runtimeOutputs = StructuredTaskScope.open()) {
      runtimeOutputs.fork(
          () ->
              Files.writeString(
                  runtimeKeyOutput, BazelRuntimeKey.calculateRuntimeKey(inputDigests, keyed) + "\n"));
      runtimeOutputs.fork(
          () ->
              Files.write(
                  runtimeClassPathOutput,
                  systemClassPath.stream()
                      .map(jar -> BazelRuntimeKey.runfilesPath(jar.getKey(), workspaceName))
                      .toList(),
                  StandardCharsets.UTF_8));
      runtimeOutputs.fork(
          () -> {
            writeStagedFileDigestsAndSessionPlan(sessionModel, staged);
            return null;
          });
      VirtualThreadFileOperations.joinFileOperations(runtimeOutputs);
    }
  }

  /**
   * The mapping of each jar of the runtime's system class path, in class path order: the core
   * deployment jars, the application's copy replacing one, then the descriptor-marked parent-first
   * runtime artifacts ({@link DevModeLauncher#systemClassPath}).
   */
  private static List<Map.Entry<String, String>> systemClassPathMappings(
      BazelApplicationModel model, RuntimeArtifacts artifacts) throws IOException {
    var mappings = new ArrayList<Map.Entry<String, String>>();
    for (Path jar :
        DevModeLauncher.systemClassPath(
            artifacts.applicationClasspath(),
            artifacts.coreDeploymentJars(),
            ExplicitApplicationModelBuilder.build(model))) {
      Map.Entry<String, String> mapping =
          artifacts.mappingsByFile().get(jar.toAbsolutePath().normalize());
      if (mapping == null) {
        throw new IOException("The runtime's system class path holds an unmapped jar: " + jar);
      }
      mappings.add(mapping);
    }
    return List.copyOf(mappings);
  }

  /**
   * Writes the runtime's staged file digests and the test action's session plan: the dev modules
   * of a session over {@code sessionModel}, the model with its test sources reduced to the test
   * targets holding the test classes, and the session's structure identity, which the staged
   * files' digests are part of (ResidentTestRuntimeSession).
   */
  private void writeStagedFileDigestsAndSessionPlan(
      BazelApplicationModel sessionModel, Map<String, String> staged) throws IOException {
    List<String> stagedFileDigests =
        BazelRuntimeKey.stagedFileDigests(inputDigests, staged, workspaceName);
    try (var planOutputs = StructuredTaskScope.open()) {
      planOutputs.fork(
          () -> Files.write(runtimeStagedFileDigestsOutput, stagedFileDigests, StandardCharsets.UTF_8));
      planOutputs.fork(
          () -> {
            List<DevModuleDeclaration> modules =
                DevSession.sessionModuleDeclarations(sessionModel, sessionModel);
            List<String> reloadableDependencyFiles =
                BazelRuntimeKey.moduleFiles(
                    inputDigests, DevSession.reloadableDependencyPaths(sessionModel));
            new TestSessionPlan(
                    ResidentTestRuntimeSession.structureIdentity(
                        sessionModel,
                        modules,
                        String.join("\n", stagedFileDigests),
                        String.join("\n", reloadableDependencyFiles)),
                    modules)
                .write(testSessionPlanOutput);
            return null;
          });
      VirtualThreadFileOperations.joinFileOperations(planOutputs);
    }
  }

  /** The target fragments the manifest {@code file} names, each read on a virtual thread of its own. */
  private static List<TargetFragment> readTargetFragments(Path file) throws IOException {
    var fragments = new ArrayList<TargetFragment>();
    VirtualThreadFileOperations.scatterAndGatherEachFile(
        readManifestLines(file),
        line -> BazelModelInputReader.readTargetFragment(Path.of(line)),
        (line, fragment) -> fragments.add(fragment));
    return List.copyOf(fragments);
  }

  /** The file at exec path {@code execPath}, as an absolute normalized path. */
  private static Path absoluteFile(String execPath) {
    return Path.of(execPath).toAbsolutePath().normalize();
  }

  private static Map<String, String> readMappings(Path path, String keyDescription)
      throws IOException {
    var result = new LinkedHashMap<String, String>();
    for (Map.Entry<String, String> entry : TabSeparatedManifestReader.readEntries(path)) {
      if (result.putIfAbsent(entry.getKey(), entry.getValue()) != null) {
        throw new BazelApplicationModelException(
            "Duplicate " + keyDescription + " '" + entry.getKey() + "' in " + path);
      }
    }
    return Collections.unmodifiableSequencedMap(result);
  }

  /** The manifest's lines, read as they stream from {@code path}, each validated as it arrives. */
  private static List<String> readManifestLines(Path path) throws IOException {
    var unique = new LinkedHashSet<String>();
    try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
      int number = 0;
      for (String line = reader.readLine(); line != null; line = reader.readLine()) {
        number++;
        if (line.isBlank() || !line.equals(line.trim())) {
          throw new BazelApplicationModelException(
              "Invalid blank or padded manifest entry at " + path + ":" + number);
        }
        if (line.indexOf('\u0000') >= 0) {
          throw new BazelApplicationModelException(
              "Invalid NUL byte in manifest entry at " + path + ":" + number);
        }
        if (!unique.add(line)) {
          throw new BazelApplicationModelException(
              "Duplicate manifest entry at " + path + ":" + number + ": " + line);
        }
      }
    }
    return List.copyOf(unique);
  }
}
