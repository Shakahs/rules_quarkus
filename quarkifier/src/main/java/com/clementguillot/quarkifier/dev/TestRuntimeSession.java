package com.clementguillot.quarkifier.dev;

import static com.clementguillot.quarkifier.dev.PreparationPhaseLog.logPreparationPhase;

import com.clementguillot.quarkifier.AugmentationMode;
import com.clementguillot.quarkifier.augmentation.AugmentationExecutor;
import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import com.clementguillot.quarkifier.model.ExplicitApplicationModelBuilder;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelReader;
import com.clementguillot.quarkifier.model.transport.DevModuleDeclaration;
import io.quarkus.bootstrap.model.ApplicationModel;
import io.quarkus.deployment.dev.DevModeContext;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.StructuredTaskScope;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Prepares the Quarkus test-mode session a Bazel test action's JVM runs, and the jar that JVM
 * starts from.
 *
 * <p>The session is upstream's test mode ({@code quarkus:test}, {@link
 * DevModeLauncher#buildTestModeContext}). Its dev modules are the action's workspace class
 * directories — the application's and every reloadable workspace dependency's — and, like every
 * other artifact the model names, the JVM reads them from the action's runfiles where the launcher
 * mounts them, at the same path in every action, so a JVM checkpointed in one action reads the same
 * paths when another restores it. Nothing is copied: the test JVM never reloads, so it runs from
 * no dev session generation. The tests' classes are read from a fixed directory, which the action
 * building a suite's checkpoint leaves empty and each test action mounts with its own test target's
 * classes, so test discovery finds only that action's classes.
 */
public final class TestRuntimeSession {

  /** The request property naming the session's serialized application model. */
  public static final String APPLICATION_MODEL = "application-model";

  /** The request property naming the session's serialized test-mode context. */
  public static final String DEV_MODE_CONTEXT = "dev-mode-context";

  private static final String SESSION_DIRECTORY = "session";
  private static final String PROJECT = "project";

  private TestRuntimeSession() {}

  /**
   * What the action brings to the session.
   *
   * @param runtimeDirectory the directory the session and the runtime jar are written into
   * @param applicationModel the action's validated TEST model
   * @param testClasses the fully qualified names of the classes the session's tests are drawn from
   * @param actionArtifactPaths each model path to the file holding it in this action's runfiles
   * @param actionRunfiles this action's runfiles directory
   * @param runtimeRunfiles where the test JVM reads this action's runfiles
   * @param applicationName the application's display name
   * @param buildProperties the declared test build properties
   * @param coreDeploymentClassPath the core deployment jars, where the test JVM reads them, in class
   *     path order
   * @param testClassesDirectory the directory the test JVM reads the tests' classes from: each
   *     action mounts its own test target's classes there, so the session holds none of them
   */
  public record ActionInputs(
      Path runtimeDirectory,
      Path applicationModel,
      List<String> testClasses,
      Map<String, Path> actionArtifactPaths,
      Path actionRunfiles,
      Path runtimeRunfiles,
      String applicationName,
      Map<String, String> buildProperties,
      List<Path> coreDeploymentClassPath,
      Path testClassesDirectory) {

    // The session's subtasks read the inputs at once, so none of them can change.
    public ActionInputs {
      testClasses = List.copyOf(testClasses);
      actionArtifactPaths = Map.copyOf(actionArtifactPaths);
      buildProperties = Map.copyOf(buildProperties);
      coreDeploymentClassPath = List.copyOf(coreDeploymentClassPath);
    }
  }

  /**
   * The jar the test JVM starts from.
   *
   * @param testModeRuntimeJar the test-mode runtime's jar, where the test JVM reads its runfiles
   * @param mainClass the test-mode runtime's main class
   * @param output the jar to write
   */
  public record RuntimeJarOutput(Path testModeRuntimeJar, String mainClass, Path output) {}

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
   * Writes the session, the request naming it and the jar the test JVM starts from.
   *
   * <p>The session's model is the action's, its test sources reduced to the test targets holding
   * the action's classes ({@link DevSession#selectTestClassOutputs}).
   *
   * @param inputs the action's inputs
   * @param requestOutput where the request properties are written
   * @param runtimeJar the jar to write
   * @throws Exception if the session cannot be prepared
   */
  public static void prepare(ActionInputs inputs, Path requestOutput, RuntimeJarOutput runtimeJar)
      throws Exception {
    logPreparationPhase("reading the application model");
    BazelApplicationModel actionModel = BazelApplicationModelReader.read(inputs.applicationModel());
    AugmentationExecutor.validateModelCompatibility(AugmentationMode.TEST, actionModel);
    BazelApplicationModel model =
        DevSession.selectTestClassOutputs(
            actionModel, inputs.testClasses(), inputs.actionArtifactPaths());
    List<DevModuleDeclaration> declarations = DevSession.sessionModuleDeclarations(model, model);
    // Every dev module is read where the test JVM reads the action's runfiles, and the tests'
    // classes from the test classes directory, which each action mounts with its own test
    // target's classes. Nothing is copied: the test JVM never reloads, so it needs no generations.
    Map<String, Path> moduleDirectories =
        runtimeDevModuleDirectories(
            declarations,
            inputs.actionArtifactPaths(),
            inputs.actionRunfiles(),
            inputs.runtimeRunfiles());
    Map<String, Path> classPaths = new HashMap<>();
    for (DevModuleDeclaration declaration : declarations) {
      classPaths.put(
          declaration.modelPath(),
          DevSession.TEST_CLASSES.equals(declaration.name())
              ? inputs.testClassesDirectory()
              : moduleDirectories.get(declaration.modelPath()));
    }
    Map<String, Path> artifacts = runtimeArtifactPaths(inputs, model, classPaths.keySet());

    // AppMakerHelper and the Web Bundler write below the project's target directory, so the
    // project is a writable Maven-layout directory of the session's own. Its test source directory
    // holds no source, so Quarkus compiles nothing; a module only the tests reach declares the
    // empty main classes directory.
    Path sessionRoot = inputs.runtimeDirectory().resolve(SESSION_DIRECTORY);
    Path project = sessionRoot.resolve(PROJECT);
    Path testSources = project.resolve("src/test/java");
    Path noClasses = project.resolve("target/no-classes");
    Files.createDirectories(project.resolve("src/main"));
    Files.createDirectories(testSources);
    Files.createDirectories(noClasses);

    logPreparationPhase("building the session's application model");
    ApplicationModel testModel =
        ExplicitApplicationModelBuilder.build(
            model,
            artifacts,
            new ExplicitApplicationModelBuilder.DevSessionPaths(classPaths, null));
    Path serializedModel = sessionRoot.resolve("application-model.json");
    Path serializedContext = sessionRoot.resolve("dev-mode-context.dat");
    // The model, the test-mode context and the runtime jar are written at once.
    try (var sessionOutputs = StructuredTaskScope.open()) {
      sessionOutputs.fork(
          () -> {
            logPreparationPhase("serializing the session's application model");
            new AppModelSerializerImpl().serialize(testModel, serializedModel);
            return null;
          });
      sessionOutputs.fork(
          () -> {
            logPreparationPhase("building and serializing the session's test-mode context");
            DevModeContext context =
                DevModeLauncher.buildTestModeContext(
                    inputs.applicationName(),
                    project,
                    testModeBuildProperties(inputs.buildProperties()),
                    testModel,
                    DevModeLauncher.ContinuousTests.readingTestClasses(
                        testSources,
                        inputs.testClassesDirectory(),
                        noClasses,
                        testModel,
                        testModel));
            try (var out = new ObjectOutputStream(Files.newOutputStream(serializedContext))) {
              out.writeObject(context);
            }
            return null;
          });
      sessionOutputs.fork(
          () -> {
            writeRuntimeJar(
                runtimeJar,
                DevModeLauncher.systemClassPath(
                    List.copyOf(artifacts.values()), inputs.coreDeploymentClassPath(), testModel));
            return null;
          });
      VirtualThreadFileOperations.joinFileOperations(sessionOutputs);
    }

    var request = new Properties();
    request.setProperty(APPLICATION_MODEL, serializedModel.toString());
    request.setProperty(DEV_MODE_CONTEXT, serializedContext.toString());
    try (OutputStream out = Files.newOutputStream(requestOutput)) {
      request.store(out, null);
    }
  }

  /**
   * The test-mode build properties: the declared ones, Quarkus told to run only the application
   * module's tests (the other modules are its libraries), and continuous testing paused, since the
   * test JVM runs exactly the tests each action selects.
   */
  static Map<String, String> testModeBuildProperties(Map<String, String> declared) {
    var properties = new LinkedHashMap<>(declared);
    properties.put("quarkus.test.only-test-application-module", "true");
    properties.put("quarkus.test.continuous-testing", "paused");
    return properties;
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

  /**
   * Writes the jar the test JVM starts from: its {@code Class-Path} is the dev jar's (the core
   * deployment jars, then the parent-first runtime artifacts, {@link
   * DevModeLauncher#systemClassPath}), followed by the test-mode runtime, whose class is the main
   * class.
   */
  private static void writeRuntimeJar(RuntimeJarOutput runtimeJar, List<Path> systemClassPath)
      throws IOException {
    logPreparationPhase("writing the runtime jar");
    String classPath =
        Stream.concat(systemClassPath.stream(), Stream.of(runtimeJar.testModeRuntimeJar()))
            .map(jar -> jar.toAbsolutePath().normalize().toUri().toString())
            .collect(Collectors.joining(" "));
    var manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, runtimeJar.mainClass());
    manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, classPath);
    try (var out = new JarOutputStream(Files.newOutputStream(runtimeJar.output()), manifest)) {
      out.flush();
    }
  }
}
