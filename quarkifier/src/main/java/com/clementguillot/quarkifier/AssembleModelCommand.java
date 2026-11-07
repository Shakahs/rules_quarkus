package com.clementguillot.quarkifier;

import com.clementguillot.quarkifier.model.transport.BazelApplicationModel;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelAssembler;
import com.clementguillot.quarkifier.file.TabSeparatedManifestReader;
import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelException;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelWriter;
import com.clementguillot.quarkifier.model.transport.BazelModelInputReader;
import com.clementguillot.quarkifier.model.transport.BazelModelInputs.TargetFragment;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.StructuredTaskScope;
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

  @Override
  public Integer call() throws IOException {
    BazelApplicationModel.Mode parsedMode;
    try {
      parsedMode = BazelApplicationModel.Mode.valueOf(mode.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException exception) {
      throw new BazelApplicationModelException("Unsupported model mode '" + mode + "'", exception);
    }
    BazelApplicationModel model;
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
    }
    BazelApplicationModelWriter.write(model, output);
    return 0;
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
