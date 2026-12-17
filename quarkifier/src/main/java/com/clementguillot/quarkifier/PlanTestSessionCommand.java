package com.clementguillot.quarkifier;

import com.clementguillot.quarkifier.dev.DevSession;
import com.clementguillot.quarkifier.dev.ResidentTestRuntimeSession;
import com.clementguillot.quarkifier.file.TabSeparatedManifestReader;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelReader;
import com.clementguillot.quarkifier.model.transport.DevModuleDeclaration;
import com.clementguillot.quarkifier.model.transport.TestSessionPlan;
import com.google.devtools.build.lib.worker.WorkerProtocol.Input;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Plans one test's request to the resident Quarkus test-mode runtime from its suite's assembled
 * model ({@link AssembleModelCommand}).
 *
 * <p>A suite's tests share one application model, one system class path and the staged files that
 * come with them, which {@code assemble-model} computes once. What differs between the suite's
 * tests is small: the classes a test runs, its JVM flags and its own data. This command adds those
 * to the suite's runtime files, reading no artifact of the model: the suite's dev module digests
 * list the test targets' class files, and the test's data are its only file inputs.
 */
@Command(
    name = "plan-test-session",
    description = "Plan a test's resident runtime session from its suite's assembled model.",
    mixinStandardHelpOptions = true)
public final class PlanTestSessionCommand implements Callable<Integer> {

  @Option(names = "--application-model", required = true, description = "The suite's TEST model.")
  private Path applicationModel;

  @Option(
      names = "--runtime-key-entries",
      required = true,
      description = "The runtime key's shared entries (assemble-model --runtime-key-entries-output).")
  private Path runtimeKeyEntries;

  @Option(
      names = "--suite-staged-file-digests",
      required = true,
      description =
          "The suite's staged file digests (assemble-model --runtime-staged-file-digests-output).")
  private Path suiteStagedFileDigests;

  @Option(
      names = "--dev-module-digests",
      required = true,
      description = "The suite's dev module digests (assemble-model --dev-module-digests-output).")
  private Path devModuleDigests;

  @Option(
      names = "--runtime-configuration",
      required = true,
      description = "The exec path of the test's runtime configuration: its JDK and JVM flags.")
  private String runtimeConfiguration;

  @Option(
      names = "--runtime-staged-inputs",
      required = true,
      description = "The path mappings of the test's own staged files: its data.")
  private Path runtimeStagedInputs;

  @Option(
      names = "--workspace-name",
      required = true,
      description = "The main repository's runfiles directory name.")
  private String workspaceName;

  @Option(
      names = "--test-classes",
      required = true,
      split = ",",
      description = "The fully qualified names of the classes the test runs.")
  private List<String> testClasses;

  @Option(names = "--runtime-key-output", required = true)
  private Path runtimeKeyOutput;

  @Option(
      names = "--runtime-staged-file-digests-output",
      required = true,
      description = "The runfiles path and digest of every file the runtime reads from its runfiles.")
  private Path runtimeStagedFileDigestsOutput;

  @Option(
      names = "--test-session-plan-output",
      required = true,
      description = "The session's structure identity and dev modules (TestSessionPlan).")
  private Path testSessionPlanOutput;

  private List<Input> inputDigests = List.of();

  public void setInputDigests(List<Input> inputs) {
    inputDigests = List.copyOf(inputs);
  }

  @Override
  public Integer call() throws IOException {
    BazelApplicationModel model = BazelApplicationModelReader.read(applicationModel);
    Set<String> moduleFiles = new LinkedHashSet<>(digests(devModuleDigests).keySet());
    BazelApplicationModel sessionModel =
        DevSession.selectTestClassOutputs(model, testClasses, moduleFiles);

    var staged = new TreeMap<>(digests(suiteStagedFileDigests));
    var dataMappings = new LinkedHashMap<String, String>();
    for (Map.Entry<String, String> entry :
        TabSeparatedManifestReader.readEntries(runtimeStagedInputs)) {
      dataMappings.putIfAbsent(entry.getKey(), entry.getValue());
    }
    for (Map.Entry<String, String> entry :
        digests(BazelRuntimeKey.stagedFileDigests(inputDigests, dataMappings, workspaceName))
            .entrySet()) {
      String suiteDigest = staged.putIfAbsent(entry.getKey(), entry.getValue());
      if (suiteDigest != null && !suiteDigest.equals(entry.getValue())) {
        throw new IOException(
            "The test's data and its suite stage different files at " + entry.getKey());
      }
    }
    List<String> stagedFileDigests =
        staged.entrySet().stream().map(entry -> entry.getKey() + "\t" + entry.getValue()).toList();

    List<DevModuleDeclaration> modules =
        DevSession.sessionModuleDeclarations(sessionModel, sessionModel);
    List<String> reloadableDependencyFiles =
        BazelRuntimeKey.moduleFiles(moduleFiles, DevSession.reloadableDependencyPaths(sessionModel));
    new TestSessionPlan(
            ResidentTestRuntimeSession.structureIdentity(
                sessionModel,
                modules,
                String.join("\n", stagedFileDigests),
                String.join("\n", reloadableDependencyFiles)),
            modules)
        .write(testSessionPlanOutput);
    Files.write(runtimeStagedFileDigestsOutput, stagedFileDigests, StandardCharsets.UTF_8);
    Files.writeString(
        runtimeKeyOutput,
        BazelRuntimeKey.configuredRuntimeKey(
                Files.readAllLines(runtimeKeyEntries, StandardCharsets.UTF_8),
                inputDigests,
                runtimeConfiguration)
            + "\n");
    return 0;
  }

  /** The {@code <path>\t<hash>/<size>} lines of the digest manifest {@code file}, by path. */
  private static Map<String, String> digests(Path file) throws IOException {
    var result = new LinkedHashMap<String, String>();
    for (Map.Entry<String, String> entry : TabSeparatedManifestReader.readEntries(file)) {
      result.put(entry.getKey(), entry.getValue());
    }
    return result;
  }

  /** The {@code <path>\t<hash>/<size>} lines {@code lines} hold, by path. */
  private static Map<String, String> digests(List<String> lines) {
    var result = new LinkedHashMap<String, String>();
    for (String line : lines) {
      int separator = line.indexOf('\t');
      result.put(line.substring(0, separator), line.substring(separator + 1));
    }
    return result;
  }
}
