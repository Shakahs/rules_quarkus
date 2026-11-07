package com.clementguillot.quarkifier.dev;

import static com.clementguillot.quarkifier.dev.PreparationPhaseLog.logPreparationPhase;

import com.clementguillot.quarkifier.AugmentationMode;
import com.clementguillot.quarkifier.augmentation.AugmentationExecutor;
import com.clementguillot.quarkifier.model.ExplicitApplicationModelBuilder;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelReader;
import com.clementguillot.quarkifier.model.transport.DevModuleDeclaration;
import io.quarkus.bootstrap.BootstrapConstants;
import io.quarkus.bootstrap.model.ApplicationModel;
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
import java.util.Map;
import java.util.Set;

/**
 * Prepares what a Bazel test action's JVM needs to run its {@code @QuarkusTest} classes through
 * JUnit Platform: the TEST application model Quarkus's test bootstrap reads ({@link
 * BootstrapConstants#SERIALIZED_TEST_APP_MODEL}), and the JVM's argument file naming it and the
 * class path.
 *
 * <p>The model's dev modules are the action's workspace class directories — the application's and
 * every reloadable workspace dependency's — and, like every other artifact the model names, the JVM
 * reads them from the action's runfiles where the launcher mounts them, at the same path in every
 * action, so a JVM checkpointed in one action reads the same paths when another restores it.
 * Nothing is copied. The tests' classes are the suite's merged test classes directory, which the
 * checkpoint action and every test action of the suite hold at the same path.
 */
public final class TestRuntimeSession {

  private static final String PROJECT = "project";
  private static final String APPLICATION_MODEL = "application-model.json";

  private TestRuntimeSession() {}

  /**
   * What the action brings to the test JVM.
   *
   * @param runtimeDirectory the directory the model and the project are written into
   * @param applicationModel the action's validated TEST model
   * @param actionArtifactPaths each model path to the file holding it in this action's runfiles
   * @param actionRunfiles this action's runfiles directory
   * @param runtimeRunfiles where the test JVM reads this action's runfiles
   * @param runtimeWorkspace the workspace's directory in {@code runtimeRunfiles}
   * @param classPath the test's runtime class path, each entry a runfiles path relative to the
   *     workspace
   * @param testClassesDirectory the suite's merged test classes directory, where the test JVM reads
   *     it
   * @param testJvmEntryPointJar the test JVM's entry point jar, where the test JVM reads it
   */
  public record ActionInputs(
      Path runtimeDirectory,
      Path applicationModel,
      Map<String, Path> actionArtifactPaths,
      Path actionRunfiles,
      Path runtimeRunfiles,
      Path runtimeWorkspace,
      List<String> classPath,
      Path testClassesDirectory,
      Path testJvmEntryPointJar) {

    public ActionInputs {
      actionArtifactPaths = Map.copyOf(actionArtifactPaths);
      classPath = List.copyOf(classPath);
    }
  }

  /**
   * Each of {@code modules}' model path to its directory where the test JVM reads this action's
   * runfiles ({@code runtimeRunfiles}, the same path in every action).
   *
   * @param modules the session's dev modules
   * @param actionArtifactPaths each model path to its path in this action's runfiles, links unresolved
   * @param actionRunfiles this action's runfiles directory
   * @param runtimeRunfiles where the test JVM reads this action's runfiles
   * @throws IOException if a module is not below this action's runfiles
   */
  public static Map<String, Path> runtimeDevModuleDirectories(
      List<DevModuleDeclaration> modules,
      Map<String, Path> actionArtifactPaths,
      Path actionRunfiles,
      Path runtimeRunfiles)
      throws IOException {
    Path runfiles = actionRunfiles.toAbsolutePath().normalize();
    var directories = new HashMap<String, Path>();
    for (DevModuleDeclaration module : modules) {
      Path actionDirectory =
          actionArtifactPaths
              .getOrDefault(module.modelPath(), Path.of(module.modelPath()))
              .toAbsolutePath()
              .normalize();
      if (!actionDirectory.startsWith(runfiles)) {
        throw new IOException(
            "Dev module " + module.modelPath() + " is outside the action's runfiles: "
                + actionDirectory);
      }
      directories.put(
          module.modelPath(),
          runtimeRunfiles.resolve(runfiles.relativize(actionDirectory).toString()));
    }
    return Map.copyOf(directories);
  }

  /**
   * Writes the test JVM's TEST application model, its project directory and its argument file.
   *
   * @param inputs the action's inputs
   * @param javaArgumentsOutput where the test JVM's argument file is written
   * @throws Exception if the model cannot be built or written
   */
  public static void prepare(ActionInputs inputs, Path javaArgumentsOutput) throws Exception {
    logPreparationPhase("reading the application model");
    BazelApplicationModel model = BazelApplicationModelReader.read(inputs.applicationModel());
    AugmentationExecutor.validateModelCompatibility(AugmentationMode.TEST, model);
    List<DevModuleDeclaration> declarations = DevSession.sessionModuleDeclarations(model, model);
    // Every test library's classes are the suite's merged test classes directory; every other dev
    // module is read where the test JVM reads the action's runfiles.
    var libraryModules = new ArrayList<DevModuleDeclaration>();
    Map<String, Path> classPaths = new HashMap<>();
    for (DevModuleDeclaration declaration : declarations) {
      if (DevSession.TEST_CLASSES.equals(declaration.name())) {
        classPaths.put(declaration.modelPath(), inputs.testClassesDirectory());
      } else {
        libraryModules.add(declaration);
      }
    }
    classPaths.putAll(
        runtimeDevModuleDirectories(
            libraryModules,
            inputs.actionArtifactPaths(),
            inputs.actionRunfiles(),
            inputs.runtimeRunfiles()));
    Map<String, Path> artifacts = runtimeArtifactPaths(inputs, model, classPaths.keySet());

    // The JVM's working directory is the project: Quarkus's test bootstrap writes below its
    // target directory (PathTestHelper.getProjectBuildDir).
    Path project = inputs.runtimeDirectory().resolve(PROJECT);
    Files.createDirectories(project.resolve("src/main"));
    Files.createDirectories(project.resolve("target"));

    logPreparationPhase("building and serializing the test JVM's application model");
    ApplicationModel testModel =
        ExplicitApplicationModelBuilder.build(
            model, artifacts, new ExplicitApplicationModelBuilder.DevSessionPaths(classPaths, null));
    Path serializedModel = inputs.runtimeDirectory().resolve(APPLICATION_MODEL);
    new AppModelSerializerImpl().serialize(testModel, serializedModel);

    logPreparationPhase("writing the test JVM's arguments");
    Files.write(
        javaArgumentsOutput,
        List.of(
            javaArgument("-D" + BootstrapConstants.SERIALIZED_TEST_APP_MODEL + "=" + serializedModel),
            "-cp",
            javaArgument(String.join(":", runtimeClassPath(inputs)))),
        StandardCharsets.UTF_8);
  }

  /**
   * The test JVM's class path: the test's runtime class path where the test JVM reads it, each entry
   * once, then the entry point jar.
   */
  private static Set<String> runtimeClassPath(ActionInputs inputs) {
    var entries = new LinkedHashSet<String>();
    for (String entry : inputs.classPath()) {
      entries.add(inputs.runtimeWorkspace().resolve(entry).normalize().toString());
    }
    entries.add(inputs.testJvmEntryPointJar().normalize().toString());
    return entries;
  }

  /** {@code value} quoted as one argument of a JVM argument file. */
  private static String javaArgument(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  /**
   * Each path of the model's nodes that is not a dev module, mapped to the file this action holds
   * it in, where the test JVM reads the action's runfiles. The action's artifact paths hold more
   * than the nodes do, such as the jars of workspace libraries whose nodes are their class
   * directories; the model does not cover those.
   */
  private static Map<String, Path> runtimeArtifactPaths(
      ActionInputs inputs, BazelApplicationModel model, Set<String> modulePaths)
      throws IOException {
    Path actionRunfiles = inputs.actionRunfiles().toAbsolutePath().normalize();
    var result = new LinkedHashMap<String, Path>();
    for (String modelPath :
        model.nodes().stream().flatMap(node -> node.paths().stream()).distinct().toList()) {
      if (modulePaths.contains(modelPath)) {
        continue;
      }
      Path actionFile = inputs.actionArtifactPaths().get(modelPath);
      if (actionFile == null) {
        throw new IOException("The action has no file for model artifact " + modelPath);
      }
      Path actionPath = actionFile.toAbsolutePath().normalize();
      if (!actionPath.startsWith(actionRunfiles)) {
        throw new IOException(
            "Model artifact " + modelPath + " is outside the action's runfiles: " + actionPath);
      }
      result.put(
          modelPath,
          inputs.runtimeRunfiles().resolve(actionRunfiles.relativize(actionPath).toString()));
    }
    // The model builder resolves each file, and fails for one the action does not hold.
    return Collections.unmodifiableSequencedMap(result);
  }
}
