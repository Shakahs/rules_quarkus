package com.clementguillot.quarkifier.dev;

import com.clementguillot.quarkifier.AugmentationException;
import com.clementguillot.quarkifier.BuildProperties;
import com.clementguillot.quarkifier.QuarkifierConfig;
import com.clementguillot.quarkifier.devhook.GenerationSwitch;
import com.clementguillot.quarkifier.maven.MavenCoordinateParser;
import com.clementguillot.quarkifier.model.ExplicitApplicationModelBuilder;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel;
import com.clementguillot.quarkifier.watcher.BazelFileWatcher;
import com.clementguillot.quarkifier.watcher.ProjectFileMirror;
import io.quarkus.bootstrap.BootstrapConstants;
import io.quarkus.bootstrap.app.QuarkusBootstrap;
import io.quarkus.bootstrap.model.ApplicationModel;
import io.quarkus.deployment.dev.DevModeContext;
import io.quarkus.deployment.dev.DevModeMain;
import io.quarkus.deployment.dev.IsolatedTestModeMain;
import io.quarkus.maven.dependency.ResolvedDependency;
import io.quarkus.paths.PathList;
import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.StructuredTaskScope.Subtask;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jboss.logging.Logger;

/**
 * Launches Quarkus in dev mode with full Dev UI support via {@code IsolatedDevModeMain}.
 *
 * <p>Creates a minimal "dev jar" with a serialized {@link DevModeContext} and a manifest classpath
 * pointing to core deployment infrastructure jars + parent-first runtime artifacts. A separate JVM
 * process runs {@link DevModeMain#main} which bootstraps {@code IsolatedDevModeMain} inside a clean
 * augment classloader.
 *
 * <p>The boundary between Bazel and dev mode is the application model. Dev mode runs what the model
 * names, and every workspace module from a {@link DevSession}: the session links each successful
 * build of the modules' Bazel directories into a generation of its own, and the application reads
 * them through the session's {@code current} link, which {@link GenerationSwitch} moves inside
 * Quarkus's scan. Bazel deletes an action's outputs before running it again, so the application
 * never reads Bazel's directories themselves. Dev mode never writes into Bazel's outputs and never
 * compiles; a source edit rebuilds through Bazel ({@code BazelFileWatcher}).
 *
 * @see <a href="../../../../../../docs/dev-mode.md">docs/dev-mode.md</a> for the full architecture
 */
@SuppressWarnings("PMD.ExceptionAsFlowControl")
public final class DevModeLauncher {

  private static final Logger LOGGER = Logger.getLogger(DevModeLauncher.class);

  private static final Path SRC_MAIN = Path.of("src", "main");

  private static final String CLASS_CHANGE_AGENT_GROUP_ID = "io.quarkus";
  private static final String CLASS_CHANGE_AGENT_ARTIFACT_ID = "quarkus-class-change-agent";

  /** The build-time property that keeps Quarkus to the application module's tests. */
  private static final String ONLY_TEST_APPLICATION_MODULE =
      "quarkus.test.only-test-application-module";

  private DevModeLauncher() {}

  /** The dev session's directory below the output directory. */
  private static final String SESSION_DIRECTORY = "dev-session";

  /**
   * Launches Quarkus dev mode in a separate JVM process.
   *
   * @param config CLI configuration including source dirs, classpath, output dir
   * @param explicitModel the validated dev application model
   * @param continuousTestModel the validated TEST model of the tests to run continuously, or
   *     {@code null} for none
   * @throws AugmentationException if dev mode fails to start
   */
  public static void launch(
      QuarkifierConfig config,
      BazelApplicationModel explicitModel,
      BazelApplicationModel continuousTestModel)
      throws AugmentationException {
    try {
      if (continuousTestModel != null
          && !continuousTestModel.applicationId().equals(explicitModel.applicationId())) {
        throw new AugmentationException(
            "The continuous tests test "
                + continuousTestModel.applicationId()
                + ", not the dev application "
                + explicitModel.applicationId());
      }
      List<DevSession.Module> modules =
          DevSession.sessionModules(explicitModel, continuousTestModel, config.artifactPaths());
      DevSession session = DevSession.start(sessionRoot(config), modules);
      ApplicationModel appModel;
      ApplicationModel testModel;
      // The dev application's model and the continuous tests' are built at once.
      try (var modelBuilds = StructuredTaskScope.<ApplicationModel>open()) {
        Subtask<ApplicationModel> appModelBuild =
            modelBuilds.fork(
                () ->
                    ExplicitApplicationModelBuilder.build(
                        explicitModel,
                        config.artifactPaths(),
                        new ExplicitApplicationModelBuilder.DevSessionPaths(
                            session.classPaths(), session.writeHookJar())));
        // The tests read the session's directories as the application does. The hook belongs to
        // the dev application alone: the tests run inside it.
        Subtask<ApplicationModel> testModelBuild =
            continuousTestModel == null
                ? null
                : modelBuilds.fork(
                    () ->
                        ExplicitApplicationModelBuilder.build(
                            continuousTestModel,
                            config.artifactPaths(),
                            new ExplicitApplicationModelBuilder.DevSessionPaths(
                                session.classPaths(), null)));
        VirtualThreadFileOperations.joinFileOperations(modelBuilds);
        appModel = appModelBuild.get();
        testModel = testModelBuild == null ? null : testModelBuild.get();
      }
      ContinuousTests tests =
          testModel == null ? null : ContinuousTests.inSession(session, appModel, testModel);
      DevModeContext context = buildDevModeContext(config, appModel, tests);

      // AppModelSerializerImpl is version-specific; each supported minor writes the format its
      // ApplicationModelSerializer reads back in the dev JVM.
      AppModelSerializerStrategy serializer = new AppModelSerializerImpl();
      Path serializedModel = session.root().resolve("application-model.json");
      Path serializedTestModel =
          testModel == null ? null : session.root().resolve("test-application-model.json");
      ProjectFileMirror projectFiles = new ProjectFileMirror(config.projectFiles());
      Path devJar;
      // The child's files are written at once: the target directory, the serialized models, the
      // dev jar and the mirrored project files.
      try (var launchFiles = StructuredTaskScope.<Path>open()) {
        // Quarkus writes build-metrics.json to the target directory, which a Bazel workspace,
        // unlike Maven's target/, does not have.
        launchFiles.fork(
            () -> Files.createDirectories(Path.of(context.getApplicationRoot().getTargetDir())));
        launchFiles.fork(
            () -> {
              serializer.serialize(appModel, serializedModel);
              return serializedModel;
            });
        if (testModel != null) {
          launchFiles.fork(
              () -> {
                serializer.serialize(testModel, serializedTestModel);
                return serializedTestModel;
              });
        }
        // Dev jar mirrors Maven's DevMojo / DevModeCommandLineBuilder.
        Subtask<Path> devJarCreation = launchFiles.fork(() -> createDevJar(context, config, appModel));
        // Mirror the project files before Quarkus performs its initial scan. Starting the child
        // first creates a race where the application can boot with the previous session's files.
        if (!projectFiles.isEmpty()) {
          launchFiles.fork(
              () -> {
                projectFiles.mirror();
                return null;
              });
        }
        VirtualThreadFileOperations.joinFileOperations(launchFiles);
        devJar = devJarCreation.get();
      }
      BazelFileWatcher watcher = startWatcherIfConfigured(config, projectFiles, session);
      Process process = null;
      try {
        process =
            startDevProcess(config, serializedModel, serializedTestModel, devJar, session.root());

        final Process devProcess = process;
        Runtime.getRuntime()
            .addShutdownHook(
                new Thread(
                    () -> {
                      devProcess.destroyForcibly();
                      if (watcher != null) {
                        watcher.close();
                      }
                    }));
        int exitCode = process.waitFor();

        if (exitCode != 0) {
          throw new AugmentationException("Dev mode process exited with code " + exitCode);
        }
      } finally {
        if (process != null && process.isAlive()) {
          process.destroyForcibly();
        }
        if (watcher != null) {
          watcher.close();
        }
      }

    } catch (AugmentationException e) {
      throw e;
    } catch (Exception e) {
      throw new AugmentationException("Failed to launch dev mode: " + e.getMessage(), e);
    }
  }

  /**
   * Merges the declared build configuration with the dev-lifecycle invariants.
   *
   * <p>Dev mode carries this same set over two channels — the child JVM's {@code -D} flags and the
   * serialized {@link DevModeContext} build-system properties — so both must derive it here.
   */
  private static java.util.Properties devBuildProperties(QuarkifierConfig config) {
    var properties =
        BuildProperties.defaults(
            config.buildProperties(), config.mainClass(), null, config.packageType());
    if (config.continuousTestModel() != null) {
      // The continuous tests are the application's: the modules beside it carry test classes of
      // their own only so that a change to them runs the tests again (ContinuousTests).
      properties.setProperty(ONLY_TEST_APPLICATION_MODULE, "true");
    }
    return properties;
  }


  /**
   * The session directory: inside the output directory, which the launcher creates per run and
   * removes on exit. Generations hard-link Bazel's outputs, so it belongs on the file system of
   * Bazel's output base; elsewhere they are copied ({@link DevSession}).
   */
  private static Path sessionRoot(QuarkifierConfig config) throws java.io.IOException {
    return config.outputDir() != null
        ? config.outputDir().toAbsolutePath().resolve(SESSION_DIRECTORY)
        : Files.createTempDirectory("quarkus-dev-session");
  }

  /** Starts the child JVM running {@link DevModeMain} from the dev jar. */
  private static Process startDevProcess(
      QuarkifierConfig config,
      Path serializedModel,
      Path serializedTestModel,
      Path devJar,
      Path sessionRoot)
      throws Exception {
    ProcessBuilder pb =
        new ProcessBuilder(
            devProcessCommand(config, serializedModel, serializedTestModel, devJar, sessionRoot));
    if (config.workspaceDir() != null) {
      pb.directory(config.workspaceDir().toFile());
    }
    pb.inheritIO();
    return pb.start();
  }

  /**
   * The child JVM's command line.
   *
   * <p>Quarkus's class-change agent, which is part of the core deployment closure, is loaded as a
   * Java agent rather than put on the classpath, as Maven's {@code DevMojo} and Gradle's {@code
   * QuarkusDev} load it. Its premain hands the JVM's {@link java.lang.instrument.Instrumentation}
   * to {@code ClassChangeAgent}, and {@code RuntimeUpdatesProcessor} attempts an
   * instrumentation-based reload (redefining changed classes in place of restarting the
   * application, when only method bodies changed) only when that is present and {@code
   * quarkus.live-reload.instrumentation} is enabled.
   *
   * <p>The session directory reaches {@link GenerationSwitch} as a system property.
   *
   * <p>With continuous tests, the child runs them as Gradle's {@code quarkusDev} has it run them:
   * it reads their TEST model from {@link BootstrapConstants#SERIALIZED_TEST_APP_MODEL}, and it
   * takes on their JVM flags, since they run inside it.
   */
  // Visible for testing
  static List<String> devProcessCommand(
      QuarkifierConfig config,
      Path serializedModel,
      Path serializedTestModel,
      Path devJar,
      Path sessionRoot)
      throws IOException {
    List<String> cmd = new ArrayList<>();
    cmd.add(System.getProperty("java.home") + "/bin/java");
    // Declared build properties and the tests' flags come first so every launcher-owned
    // setting below wins any key conflict: the JVM keeps the last `-D` for a name.
    // This matches the ordering the test launcher pins.
    var buildProperties = devBuildProperties(config);
    buildProperties.stringPropertyNames().stream()
        .sorted()
        .map(name -> "-D" + name + "=" + buildProperties.getProperty(name))
        .forEach(cmd::add);
    if (serializedTestModel != null) {
      cmd.addAll(config.continuousTestJvmFlags());
      cmd.add(
          "-D"
              + BootstrapConstants.SERIALIZED_TEST_APP_MODEL
              + "="
              + serializedTestModel.toAbsolutePath());
    }
    cmd.add("-XX:+UseCompactObjectHeaders");
    cmd.add("-Djava.util.logging.manager=org.jboss.logmanager.LogManager");
    cmd.add("-D" + GenerationSwitch.SESSION_PROPERTY + "=" + sessionRoot.toAbsolutePath());
    // Required for jboss-threads on Java 24+
    cmd.add("--add-opens");
    cmd.add("java.base/java.lang=ALL-UNNAMED");
    // Quarkus's own dev-mode command line opens this package as well.
    cmd.add("--add-opens");
    cmd.add("java.base/java.lang.invoke=ALL-UNNAMED");
    classChangeAgent(config).ifPresent(agent -> cmd.add("-javaagent:" + agent.toAbsolutePath()));
    cmd.add(
        "-D" + BootstrapConstants.SERIALIZED_APP_MODEL + "=" + serializedModel.toAbsolutePath());
    cmd.add("-jar");
    cmd.add(devJar.toAbsolutePath().toString());
    return cmd;
  }

  /** The class-change agent jar among the core deployment jars, if the closure has one. */
  private static Optional<Path> classChangeAgent(QuarkifierConfig config) throws IOException {
    Map<Path, MavenCoordinateParser.Coordinates> coordinates =
        parseCoordinates(config.coreDeploymentClasspath());
    return config.coreDeploymentClasspath().stream()
        .filter(jar -> isClassChangeAgent(coordinates.get(jar)))
        .findFirst();
  }

  /**
   * The Maven coordinates of each of {@code jars}, each parsed on a virtual thread of its own
   * ({@link VirtualThreadFileOperations}): parsing resolves the jar's links, and reads a jar whose
   * path has no Maven layout.
   */
  private static Map<Path, MavenCoordinateParser.Coordinates> parseCoordinates(
      Collection<Path> jars) throws IOException {
    var coordinates = new ConcurrentHashMap<Path, MavenCoordinateParser.Coordinates>();
    VirtualThreadFileOperations.applyToEachFile(
        Set.copyOf(jars), jar -> coordinates.put(jar, MavenCoordinateParser.parse(jar)));
    return Map.copyOf(coordinates);
  }

  private static boolean isClassChangeAgent(MavenCoordinateParser.Coordinates coords) {
    return CLASS_CHANGE_AGENT_GROUP_ID.equals(coords.groupId())
        && CLASS_CHANGE_AGENT_ARTIFACT_ID.equals(coords.artifactId());
  }

  /** Starts the hot-reload file watcher when there are targets to rebuild and inputs to watch. */
  private static BazelFileWatcher startWatcherIfConfigured(
      QuarkifierConfig config, ProjectFileMirror projectFiles, DevSession session)
      throws Exception {
    if (config.bazelTargets().isEmpty()
        || (config.sourceDirs().isEmpty()
            && config.watchDirs().isEmpty()
            && config.resources().isEmpty()
            && config.codegenInputDirs().isEmpty())) {
      return null;
    }
    LOGGER.debug("[hot-reload] Starting file watcher...");
    return BazelFileWatcher.startInBackground(config, projectFiles, session);
  }

  /**
   * Creates a minimal JAR with a serialized {@link DevModeContext} and a manifest {@code
   * Class-Path} containing core deployment infrastructure jars and parent-first runtime artifacts.
   */
  private static Path createDevJar(
      DevModeContext context, QuarkifierConfig config, ApplicationModel appModel) throws Exception {
    Path tempFile = Files.createTempFile("quarkus-dev", ".jar");
    tempFile.toFile().deleteOnExit();

    Manifest manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, DevModeMain.class.getName());
    manifest
        .getMainAttributes()
        .put(Attributes.Name.CLASS_PATH, buildManifestClassPath(config, appModel));

    try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tempFile))) {
      out.putNextEntry(new ZipEntry("META-INF/"));
      out.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
      manifest.write(out);

      out.putNextEntry(new ZipEntry(DevModeMain.DEV_MODE_CONTEXT));
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      try (ObjectOutputStream obj = new ObjectOutputStream(bytes)) {
        obj.writeObject(context);
      }
      out.write(bytes.toByteArray());
    }

    return tempFile;
  }

  /**
   * Builds the dev jar's {@code Class-Path}: dev process infrastructure jars (deduplicated by
   * artifactId) followed by parent-first runtime artifacts not already covered by that set.
   *
   * <p>For jars that also exist on the application classpath, the application classpath version is
   * preferred — the ApplicationModel references that jar file, and the system classloader must use
   * the same file to avoid dual-classloader class identity conflicts.
   *
   * <p>The class-change agent is left out: the JVM loads it as a Java agent (see {@link
   * #devProcessCommand}), which already places it on the system class path.
   */
  // Visible for testing
  static String buildManifestClassPath(QuarkifierConfig config, ApplicationModel appModel)
      throws IOException {
    return systemClassPath(config.applicationClasspath(), config.coreDeploymentClasspath(), appModel)
        .stream()
        .map(jar -> jar.toAbsolutePath().toUri().toString())
        .collect(Collectors.joining(" "));
  }

  /**
   * The jars of the dev jar's {@code Class-Path}, in order, as {@link
   * #buildManifestClassPath(QuarkifierConfig, ApplicationModel)} describes them.
   *
   * @param applicationClasspath the application's artifacts, whose copy of a core deployment jar
   *     replaces it
   * @param coreDeploymentClasspath the core deployment jars
   * @param appModel the application model, which marks the parent-first runtime artifacts
   * @return the system class path's jars
   * @throws IOException if a jar's coordinates cannot be parsed
   */
  public static List<Path> systemClassPath(
      List<Path> applicationClasspath,
      List<Path> coreDeploymentClasspath,
      ApplicationModel appModel)
      throws IOException {
    // Every jar's coordinates are parsed at once: the application's, the core deployment jars and
    // the parent-first artifacts'.
    Map<Path, MavenCoordinateParser.Coordinates> coordinates =
        parseCoordinates(
            Stream.of(applicationClasspath, coreDeploymentClasspath, parentFirstJars(appModel))
                .flatMap(List::stream)
                .toList());
    Map<String, Path> appCpByArtifactId = new LinkedHashMap<>();
    for (Path jar : applicationClasspath) {
      appCpByArtifactId.put(coordinates.get(jar).artifactId(), jar);
    }

    var classPath = new ArrayList<Path>();
    Set<String> addedToManifest = new HashSet<>();
    for (Path jar : coreDeploymentClasspath) {
      var coords = coordinates.get(jar);
      if (addedToManifest.contains(coords.artifactId()) || isClassChangeAgent(coords)) {
        continue;
      }
      classPath.add(appCpByArtifactId.getOrDefault(coords.artifactId(), jar));
      addedToManifest.add(coords.artifactId());
    }

    for (Path jar :
        collectParentFirstRuntimeJars(coreDeploymentClasspath, appModel, coordinates)) {
      var coords = coordinates.get(jar);
      if (!addedToManifest.contains(coords.artifactId())) {
        classPath.add(jar);
        addedToManifest.add(coords.artifactId());
      }
    }

    return List.copyOf(classPath);
  }

  /**
   * Finds runtime jars that extensions declare must be on the parent classloader, excluding those
   * already covered by the core deployment classpath. Matches Maven's {@code
   * ConfiguredClassLoading.getParentFirstArtifacts()}.
   */
  // Visible for testing
  static List<Path> collectParentFirstRuntimeJars(
      QuarkifierConfig config, ApplicationModel appModel) throws IOException {
    return collectParentFirstRuntimeJars(
        config.coreDeploymentClasspath(),
        appModel,
        parseCoordinates(config.coreDeploymentClasspath()));
  }

  /** The jars of every parent-first dependency of {@code appModel}, the core artifacts' among them. */
  private static List<Path> parentFirstJars(ApplicationModel appModel) {
    var jars = new ArrayList<Path>();
    for (ResolvedDependency dependency : appModel.getDependencies()) {
      if (dependency.isClassLoaderParentFirst()) {
        for (Path path : dependency.getResolvedPaths()) {
          if (path.toString().endsWith(".jar")) {
            jars.add(path);
          }
        }
      }
    }
    return jars;
  }

  private static List<Path> collectParentFirstRuntimeJars(
      List<Path> coreDeploymentClasspath,
      ApplicationModel appModel,
      Map<Path, MavenCoordinateParser.Coordinates> coordinates) {
    Set<String> coreArtifactIds = new HashSet<>();
    for (Path jar : coreDeploymentClasspath) {
      coreArtifactIds.add(coordinates.get(jar).artifactId());
    }

    var parentFirstJars = new LinkedHashSet<Path>();
    for (ResolvedDependency dependency : appModel.getDependencies()) {
      if (!dependency.isClassLoaderParentFirst()
          || coreArtifactIds.contains(dependency.getArtifactId())) {
        continue;
      }
      for (Path path : dependency.getResolvedPaths()) {
        if (path.toString().endsWith(".jar")) {
          parentFirstJars.add(path);
        }
      }
    }
    return new ArrayList<>(parentFirstJars);
  }

  /**
   * Builds a {@link DevModeContext} configured for Bazel-managed dev mode.
   *
   * <p>The modules are the model's: the application's own, and one per reloadable workspace
   * dependency, each over its class directory in the dev session ({@link #moduleBuilder}).
   */
  static DevModeContext buildDevModeContext(QuarkifierConfig config, ApplicationModel appModel) {
    return buildDevModeContext(config, appModel, null);
  }

  /**
   * What continuous testing adds to the dev context.
   *
   * <p>The application module's tests run from the session's merged test class directory. Quarkus
   * looks for changed classes, and runs the tests they affect, when a test source changes; their
   * one source directory is the {@code trigger}, which {@link GenerationSwitch} writes to whenever
   * the application moves to a new build.
   *
   * <p>A workspace artifact only the tests reach is a module of its own, its classes declared as
   * its tests' over an empty main directory: Quarkus then finds a change to it as a change to test
   * classes, which runs the tests again, rather than as an application change, which restarts the
   * application. Quarkus is told to run no module's tests but the application's.
   *
   * @param trigger the directory {@link GenerationSwitch} writes to when it moves to a new build
   * @param classes the tests' class directory in the current generation
   * @param noClasses an empty directory: the main classes of a module only the tests reach
   * @param testOnlyModules the workspace dependencies only the tests reach
   */
  record ContinuousTests(
      Path trigger, Path classes, Path noClasses, List<ResolvedDependency> testOnlyModules) {

    /** The continuous tests of {@code testModel}, run in {@code session} beside {@code appModel}. */
    static ContinuousTests inSession(
        DevSession session, ApplicationModel appModel, ApplicationModel testModel) {
      return readingTestClasses(
          session.testTrigger(), session.testClasses(), session.noClasses(), appModel, testModel);
    }

    /**
     * The continuous tests of {@code testModel} beside {@code appModel}, their classes read from
     * {@code classes}.
     */
    static ContinuousTests readingTestClasses(
        Path trigger,
        Path classes,
        Path noClasses,
        ApplicationModel appModel,
        ApplicationModel testModel) {
      var devModules = new HashSet<>(appModel.getReloadableWorkspaceDependencies());
      return new ContinuousTests(
          trigger,
          classes,
          noClasses,
          reloadableWorkspaceDependencies(testModel).stream()
              .filter(dependency -> !devModules.contains(dependency.getKey()))
              .toList());
    }
  }

  /**
   * Builds a {@link DevModeContext} configured for Bazel-managed dev mode, with the continuous
   * tests' units when there are any.
   *
   * @param tests the continuous tests, or {@code null} for none
   */
  static DevModeContext buildDevModeContext(
      QuarkifierConfig config, ApplicationModel appModel, ContinuousTests tests) {
    var context = new DevModeContext();
    context.setAbortOnFailedStart(true);
    context.setLocalProjectDiscovery(false);
    context.setMode(QuarkusBootstrap.Mode.DEV);
    context.setBaseName(config.appName() != null ? config.appName() : "quarkus-app");
    context.setArgs(new String[0]);

    // The project root is a directory in the user's source tree, not Bazel's output directory,
    // so that the Dev UI "Workspace" tab shows the real sources. Prefer the application's own
    // module over the workspace root: extensions look for a Maven layout there.
    Path workspaceRoot = config.workspaceDir() != null ? config.workspaceDir() : config.outputDir();
    if (config.workspaceDir() == null) {
      LOGGER.warn(
          "Workspace directory not set. Dev UI workspace tab will not show source files."
              + " Use 'bazel run' to launch dev mode.");
    }
    Path projectRoot = applicationModuleRoot(config, workspaceRoot).orElse(workspaceRoot);
    context.setProjectDir(projectRoot.toAbsolutePath().toFile());

    // Platform properties for SmallRye Config expression resolution
    devBuildProperties(config)
        .forEach((k, v) -> context.getBuildSystemProperties().put((String) k, (String) v));

    addModules(context, appModel, tests, projectRoot, config.appName());
    return context;
  }

  /**
   * Builds the {@link DevModeContext} of upstream's test mode ({@code quarkus:test}), as Maven's
   * {@code TestMojo} and Gradle's {@code quarkusTest} configure it: {@link
   * QuarkusBootstrap.Mode#CONTINUOUS_TEST} with {@link IsolatedTestModeMain} as the entry point. No
   * application runs; the application module's tests run against {@code testModel}, which holds
   * their dependencies, from the session's directories ({@code tests}).
   *
   * @param appName the application's display name
   * @param projectRoot a writable Maven-layout project directory
   * @param buildProperties the build system properties
   * @param testModel the TEST application model over the session's directories
   * @param tests the session's test directories
   */
  static DevModeContext buildTestModeContext(
      String appName,
      Path projectRoot,
      Map<String, String> buildProperties,
      ApplicationModel testModel,
      ContinuousTests tests) {
    var context = new DevModeContext();
    context.setAbortOnFailedStart(true);
    context.setLocalProjectDiscovery(false);
    context.setMode(QuarkusBootstrap.Mode.CONTINUOUS_TEST);
    context.setAlternateEntryPoint(IsolatedTestModeMain.class.getName());
    context.setBaseName(appName);
    context.setArgs(new String[0]);
    context.setProjectDir(projectRoot.toAbsolutePath().toFile());
    context.getBuildSystemProperties().putAll(buildProperties);
    addModules(context, testModel, tests, projectRoot, appName);
    return context;
  }

  /** Adds the application module and one module per reloadable workspace dependency. */
  private static void addModules(
      DevModeContext context,
      ApplicationModel appModel,
      ContinuousTests tests,
      Path projectRoot,
      String appName) {
    ResolvedDependency application = appModel.getAppArtifact();
    var applicationModule =
        moduleBuilder(
            application,
            appName != null ? appName : application.getArtifactId(),
            projectRoot,
            // targetDir must be a child of projectRoot so that WorkspaceProcessor (which does
            // targetDir.getParent() to find the project root) shows the correct source tree.
            // launch() creates it, since Bazel workspaces don't have a target/ dir.
            projectRoot.resolve("target"));
    if (tests != null) {
      testUnit(applicationModule, tests.classes().toString(), tests.trigger());
    }
    context.setApplicationRoot(applicationModule.build());
    for (ResolvedDependency dependency : reloadableWorkspaceDependencies(appModel)) {
      context
          .getAdditionalModules()
          .add(
              moduleBuilder(
                      dependency,
                      dependency.getArtifactId(),
                      dependency.getWorkspaceModule().getModuleDir().toPath(),
                      null)
                  .build());
    }
    if (tests != null) {
      for (ResolvedDependency dependency : tests.testOnlyModules()) {
        var module =
            moduleBuilder(
                dependency,
                dependency.getArtifactId(),
                dependency.getWorkspaceModule().getModuleDir().toPath(),
                null);
        String classes = classDirectory(dependency);
        String noClasses = tests.noClasses().toAbsolutePath().toString();
        module.setClassesPath(noClasses).setResourcesOutputPath(noClasses);
        context.getAdditionalModules().add(testUnit(module, classes, tests.trigger()).build());
      }
    }
  }

  /**
   * Declares {@code classes} the module's test classes, with no test sources Quarkus could compile:
   * its one test source directory is the dev session's trigger, which holds no source file.
   */
  private static DevModeContext.ModuleInfo.Builder testUnit(
      DevModeContext.ModuleInfo.Builder module, String classes, Path trigger) {
    return module
        .setTestSourcePaths(PathList.of(trigger.toAbsolutePath()))
        .setTestClassesPath(classes)
        .setTestResourcePaths(PathList.empty())
        .setTestResourcesOutputPath(classes);
  }

  /**
   * The workspace dependencies Quarkus reloads, in model order: exactly the ones {@code
   * CuratedApplication} puts in the reloadable classloader. Each is a dev module, so that Quarkus's
   * scan covers every directory a restart reloads.
   */
  // Visible for testing
  static List<ResolvedDependency> reloadableWorkspaceDependencies(ApplicationModel appModel) {
    var reloadableKeys = appModel.getReloadableWorkspaceDependencies();
    return appModel.getDependencies().stream()
        .filter(
            dependency ->
                dependency.getWorkspaceModule() != null
                    && dependency.isRuntimeCp()
                    && dependency.isJar()
                    && dependency.isReloadable()
                    && reloadableKeys.contains(dependency.getKey()))
        .toList();
  }

  /**
   * The Maven-layout root of the module owning the application: the parent of the {@code src/main}
   * directory that holds its declared sources and resources.
   *
   * <p>Quarkus takes the build target directory from the dev context, and an extension that wants
   * the project it is building for walks up from there looking for a {@code src/main} marker —
   * Web Bundler's project scanner does, and reports no project root at all when the walk reaches
   * the filesystem root. A Bazel workspace root has no Maven layout, so the walk has to start
   * inside the application's own module. {@code quarkus_app} treats its first dep as the
   * application and the rule emits source and resource directories in dep order, which makes the
   * first entry with a {@code src/main} ancestor that module.
   *
   * <p>A module outside the workspace is not the application's: the directories are resolved
   * against the workspace root before they reach the launcher, so anything else is a relative
   * path that resolved against the current directory instead.
   */
  // Visible for testing
  static Optional<Path> applicationModuleRoot(QuarkifierConfig config, Path workspaceRoot) {
    Path workspace = workspaceRoot.toAbsolutePath();
    return Stream.concat(config.sourceDirs().stream(), config.resources().stream())
        .map(DevModeLauncher::mavenLayoutRoot)
        .flatMap(Optional::stream)
        .filter(root -> root.startsWith(workspace))
        .findFirst();
  }

  /** The module a {@code src/main} path belongs to, or empty when there is no such ancestor. */
  private static Optional<Path> mavenLayoutRoot(Path directory) {
    for (Path path = directory.toAbsolutePath(); path != null; path = path.getParent()) {
      if (path.endsWith(SRC_MAIN)) {
        // src/main is two elements, so the module is the grandparent.
        return Optional.ofNullable(path.getParent()).map(Path::getParent);
      }
    }
    return Optional.empty();
  }

  /**
   * Builds the {@link DevModeContext.ModuleInfo} of one model artifact: its class path is the
   * directory the model resolves it to, the dev session's directory for it, which holds the files
   * of the last build the session published.
   *
   * <p>The module declares no sources. Quarkus compiles whatever it finds under a module's sources
   * into the module's class path, and a module's class path here holds Bazel's outputs: Bazel owns
   * every compile, and its outputs are read-only to dev mode. With no sources, Quarkus's scan
   * reads the directory and never writes to it — it neither compiles into it nor deletes a class
   * whose source it cannot find.
   *
   * <p>The directory is the module's resource root as well as its class root, and deliberately its
   * only one. {@code RuntimeUpdatesProcessor.checkForFileChange} reads declared resource paths when
   * it has them and copies changed files out of them, and scans the classes directory only when it
   * has none — so declaring the workspace's resource directories would make Quarkus copy out of
   * the source tree and leave what Bazel writes unwatched. An extension that watches by classpath
   * location would then never see a rebuild: the Web Bundler registers such a watch over its whole
   * web root, which is how a relinked browser module reaches the running application at all.
   *
   * @param artifact the application artifact or a reloadable workspace dependency
   * @param name the module's display name
   * @param projectDirectory the workspace directory the module's sources live in
   * @param targetDir the module's build target directory, or {@code null} for a dependency
   * @throws IllegalStateException if the model does not resolve the artifact to exactly one path
   */
  private static DevModeContext.ModuleInfo.Builder moduleBuilder(
      ResolvedDependency artifact, String name, Path projectDirectory, Path targetDir) {
    String classesPath = classDirectory(artifact);
    var builder =
        new DevModeContext.ModuleInfo.Builder()
            .setArtifactKey(artifact.getKey())
            .setName(name)
            .setProjectDirectory(projectDirectory.toAbsolutePath().toString())
            .setSourcePaths(PathList.empty())
            .setClassesPath(classesPath)
            .setResourcePaths(PathList.empty())
            .setResourcesOutputPath(classesPath);
    if (targetDir != null) {
      builder.setTargetDir(targetDir.toAbsolutePath().toString());
    }
    return builder;
  }

  /** The one directory the model resolves {@code artifact} to. */
  private static String classDirectory(ResolvedDependency artifact) {
    // Quarkus reads a module's class path as a single directory when it scans for changed
    // resources, so an artifact the model spreads over several paths has no faithful module.
    var paths = artifact.getResolvedPaths();
    if (paths.size() != 1) {
      throw new IllegalStateException(
          "Dev module "
              + artifact.toCompactCoords()
              + " must resolve to exactly one class directory, got "
              + paths);
    }
    return paths.iterator().next().toAbsolutePath().toString();
  }
}
