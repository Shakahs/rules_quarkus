package com.clementguillot.quarkifier.dev;

import static com.clementguillot.quarkifier.dev.PreparationPhaseLog.logPreparationPhase;

import com.clementguillot.quarkifier.AugmentationMode;
import com.clementguillot.quarkifier.augmentation.AugmentationExecutor;
import com.clementguillot.quarkifier.file.TabSeparatedManifestReader;
import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import com.clementguillot.quarkifier.model.ExplicitApplicationModelBuilder;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelReader;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModelWriter;
import com.clementguillot.quarkifier.model.transport.DevModuleDeclaration;
import com.clementguillot.quarkifier.model.transport.TestSessionPlan;
import io.quarkus.bootstrap.model.ApplicationModel;
import io.quarkus.deployment.dev.DevModeContext;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.TreeMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.StructuredTaskScope.Subtask;
import java.util.concurrent.atomic.LongAdder;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.stream.Collectors;

/**
 * Prepares one Bazel test action's request to the guest's resident Quarkus test-mode runtime.
 *
 * <p>The runtime is upstream's test mode ({@code quarkus:test}, {@link
 * DevModeLauncher#buildTestModeContext}): one JVM whose application model and Quarkus session
 * outlive the actions it serves. Each action's workspace class directories — the application's,
 * every reloadable workspace dependency's, and its test classes — are its dev modules ({@link
 * DevSession}). Everything else the model names, the external artifacts above all, belongs to the
 * runtime and is read from the runfiles the runtime staged when it started: the runtime key covers
 * exactly those, so they are the same files.
 *
 * <p>An action whose model has the same structure as the one the runtime runs — the same model with
 * its dev modules' directories named by module — publishes its directories as the session's next
 * generation, and the runtime switches to it as dev mode's hot reload does. Model assembly computes
 * the structure and the dev modules into the action's session plan ({@link TestSessionPlan}), so
 * only an action starting a session reads the application model. An action with another
 * structure, a different set of test fixture libraries say, gets a session of its own, and the
 * runtime starts a new Quarkus application model in the same JVM for it.
 *
 * <p>Bazel unmounts the action's workspace when the action ends, so a generation copies its files
 * out of it rather than linking them.
 */
public final class ResidentTestRuntimeSession {

  /** The file naming the structure of the session the runtime runs. The runtime writes it. */
  public static final String ACTIVE_STRUCTURE = "active-structure";

  /** The request's operation: publish into the running session, or start a new one. */
  public static final String OPERATION = "operation";

  /** {@value #OPERATION}: switch the running session to the published generation. */
  public static final String HOT_RELOAD = "hot-reload";

  /** {@value #OPERATION}: start a new Quarkus test-mode application model for the session. */
  public static final String BOOTSTRAP = "bootstrap";

  /** The request property naming the session directory. */
  public static final String SESSION = "session";

  /** The request property naming the session's structure identity. */
  public static final String STRUCTURE = "structure";

  /** The request property naming the serialized application model of a new session. */
  public static final String APPLICATION_MODEL = "application-model";

  /** The request property naming the serialized test-mode context of a new session. */
  public static final String DEV_MODE_CONTEXT = "dev-mode-context";

  private static final String SESSIONS = "sessions";
  private static final String PROJECT = "project";

  private ResidentTestRuntimeSession() {}

  /**
   * What one action brings to the runtime.
   *
   * @param runtimeDirectory the runtime's directory, named by its runtime key
   * @param applicationModel this action's TEST model, which only a new session reads
   * @param sessionPlan the session's structure identity and dev modules, as model assembly
   *     computed them from the model
   * @param actionArtifactPaths each model path to the file holding it in this action's runfiles
   * @param actionRunfiles this action's runfiles directory
   * @param runtimeRunfiles the runfiles the runtime staged when it started
   * @param applicationName the application's display name
   * @param buildProperties the declared test build properties
   * @param moduleFileDigests each dev module file's content digest, as Bazel knows it, by {@code
   *     <model path>/<path in the module>} ({@link DevSession#start(Path, List, boolean, Map)})
   */
  public record ActionInputs(
      Path runtimeDirectory,
      Path applicationModel,
      TestSessionPlan sessionPlan,
      Map<String, Path> actionArtifactPaths,
      Path actionRunfiles,
      Path runtimeRunfiles,
      String applicationName,
      Map<String, String> buildProperties,
      Map<String, String> moduleFileDigests) {

    // The session's subtasks read the inputs at once, so none of them can change.
    public ActionInputs {
      actionArtifactPaths = Map.copyOf(actionArtifactPaths);
      buildProperties = Map.copyOf(buildProperties);
      moduleFileDigests = Map.copyOf(moduleFileDigests);
    }
  }

  /**
   * The jar the runtime's JVM runs, written for the action that starts the runtime.
   *
   * @param systemClassPath the jars of the runtime's system class path, in its staged runfiles, in
   *     class path order (AssembleModelCommand's {@code --runtime-class-path-output})
   * @param workerJar the guest test worker jar, in the runtime's staged runfiles
   * @param workerMainClass the worker's main class
   * @param output the jar to write
   */
  public record RuntimeJarOutput(
      List<Path> systemClassPath, Path workerJar, String workerMainClass, Path output) {

    public RuntimeJarOutput {
      systemClassPath = List.copyOf(systemClassPath);
    }
  }

  /**
   * The session's dev modules in the runtime's runfiles, which each action synchronizes as it does
   * the runtime's other files, so a generation hard-links its files rather than copying them out of
   * the action's workspace.
   *
   * @param runfilesDirectories each module's model path to its directory below the runfiles
   * @param fileDigests the runfiles path and content digest of every file of the modules
   */
  public record StagedDevModules(
      Map<String, String> runfilesDirectories, Map<String, String> fileDigests) {

    public StagedDevModules {
      runfilesDirectories = Map.copyOf(runfilesDirectories);
      fileDigests = Map.copyOf(fileDigests);
    }

    /** Each module's model path to its directory in {@code runtimeRunfiles}. */
    public Map<String, Path> stagedDirectories(Path runtimeRunfiles) {
      var directories = new HashMap<String, Path>();
      runfilesDirectories.forEach(
          (modelPath, directory) -> directories.put(modelPath, runtimeRunfiles.resolve(directory)));
      return Map.copyOf(directories);
    }
  }

  /**
   * Where the runtime's runfiles hold the session plan's dev modules, and the digest of each of
   * their files: the module files' digests model assembly recorded, by {@code <model path>/<path in
   * the module>}, each placed below its module's directory in this action's runfiles.
   *
   * @param sessionPlan the session's dev modules
   * @param actionArtifactPaths each model path to its path in this action's runfiles, links unresolved
   * @param moduleFileDigests each dev module file's digest, by {@code <model path>/<path in the module>}
   * @param actionRunfiles this action's runfiles directory
   * @throws IOException if a module is not below this action's runfiles
   */
  public static StagedDevModules stagedDevModules(
      TestSessionPlan sessionPlan,
      Map<String, Path> actionArtifactPaths,
      Map<String, String> moduleFileDigests,
      Path actionRunfiles)
      throws IOException {
    Path runfiles = actionRunfiles.toAbsolutePath().normalize();
    var directories = new HashMap<String, String>();
    for (DevModuleDeclaration module : sessionPlan.modules()) {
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
      directories.put(module.modelPath(), runfiles.relativize(actionDirectory).toString());
    }
    var fileDigests = new HashMap<String, String>();
    moduleFileDigests.forEach(
        (moduleFile, digest) -> {
          // A module's files are below its model path; modules do not nest.
          for (int separator = moduleFile.indexOf('/');
              separator > 0;
              separator = moduleFile.indexOf('/', separator + 1)) {
            String directory = directories.get(moduleFile.substring(0, separator));
            if (directory != null) {
              fileDigests.put(directory + moduleFile.substring(separator), digest);
              return;
            }
          }
        });
    return new StagedDevModules(directories, fileDigests);
  }

  /**
   * The record, in the runtime's runfiles, of the digest of each file they hold: the staged file
   * digests of the action that last synchronized them.
   */
  public static final String STAGED_FILE_DIGESTS = ".staged-file-digests";

  /** Up to how many outdated staged files a synchronization names in the action's log. */
  private static final int LISTED_OUTDATED_FILES = 32;

  /**
   * Synchronizes the runtime's runfiles to the files this action stages, its dev modules' among
   * them, before each action's request: Firecracker unmounts the action's workspace between
   * actions, so the resident JDK and class loaders must not read it. The runtime's runfiles outlive
   * the runtimes that read them, so only a file whose digest differs from the one {@value
   * #STAGED_FILE_DIGESTS} records is copied, and a recorded file the action no longer stages is
   * deleted, each on a virtual thread of its own ({@link VirtualThreadFileOperations}). A file is
   * copied with its attributes, so the staged JDK stays executable and a class keeps Bazel's
   * modification time, and a runfiles link as the file it links to. A copy replaces a staged file's
   * link, so a session generation still holding the file it replaces keeps that one.
   *
   * <p>The record is deleted before the first file changes and written after the last, so a
   * synchronization that did not finish leaves no record, and the next one copies every file.
   *
   * @param stagedFileDigests the file holding the runfiles path and digest of every file to stage
   *     that is no dev module's (PlanTestSessionCommand's {@code
   *     --runtime-staged-file-digests-output})
   * @param devModules the session's dev modules ({@link #stagedDevModules})
   */
  public static void synchronizeRuntimeRunfiles(
      Path stagedFileDigests,
      StagedDevModules devModules,
      Path actionRunfiles,
      Path runtimeRunfiles)
      throws IOException {
    Path record = runtimeRunfiles.resolve(STAGED_FILE_DIGESTS);
    Map<String, String> wantedDigests;
    Map<String, String> stagedDigests;
    // The action's digests and the runtime's record are read at once.
    try (var digestReads = StructuredTaskScope.<Map<String, String>>open()) {
      Subtask<Map<String, String>> wantedRead =
          digestReads.fork(() -> readStagedFileDigests(stagedFileDigests));
      Subtask<Map<String, String>> recordRead =
          digestReads.fork(() -> readStagedFileDigestRecord(record));
      VirtualThreadFileOperations.joinFileOperations(digestReads);
      var wanted = new TreeMap<>(wantedRead.get());
      wanted.putAll(devModules.fileDigests());
      wantedDigests = Collections.unmodifiableSortedMap(wanted);
      stagedDigests = recordRead.get();
    }
    Files.deleteIfExists(record);
    List<String> outdatedFiles = new ArrayList<>();
    wantedDigests.forEach(
        (path, digest) -> {
          if (!digest.equals(stagedDigests.get(path))) {
            outdatedFiles.add(path);
          }
        });
    for (String stagedPath : stagedDigests.keySet()) {
      if (!wantedDigests.containsKey(stagedPath)) {
        outdatedFiles.add(stagedPath);
      }
    }
    var copiedFilesByRepository = new ConcurrentHashMap<String, RunfilesCopyMeasurement>();
    long copyStart = System.nanoTime();
    VirtualThreadFileOperations.applyToEachFile(
        outdatedFiles,
        stagedPath -> {
          Path staged = runtimeRunfiles.resolve(stagedPath);
          if (!wantedDigests.containsKey(stagedPath)) {
            Files.deleteIfExists(staged);
            return;
          }
          long directoryStart = System.nanoTime();
          Files.createDirectories(staged.getParent());
          long fileStart = System.nanoTime();
          Files.copy(
              actionRunfiles.resolve(stagedPath),
              staged,
              StandardCopyOption.REPLACE_EXISTING,
              StandardCopyOption.COPY_ATTRIBUTES);
          long fileEnd = System.nanoTime();
          copiedFilesByRepository
              .computeIfAbsent(runfilesRepository(stagedPath), RunfilesCopyMeasurement::new)
              .record(Files.size(staged), fileStart - directoryStart, fileEnd - fileStart);
        });
    if (outdatedFiles.size() <= LISTED_OUTDATED_FILES) {
      logPreparationPhase("outdated staged files: " + String.join(", ", outdatedFiles));
    }
    logRunfilesCopy(
        outdatedFiles.size(),
        wantedDigests.size(),
        System.nanoTime() - copyStart,
        copiedFilesByRepository.values());
    // A module whose directory holds no file, an export-only library's, is staged as a directory.
    VirtualThreadFileOperations.applyToEachFile(
        devModules.runfilesDirectories().values(),
        directory -> Files.createDirectories(runtimeRunfiles.resolve(directory)));
    Files.createDirectories(runtimeRunfiles);
    Files.write(
        record,
        wantedDigests.entrySet().stream()
            .map(digest -> digest.getKey() + "\t" + digest.getValue())
            .toList(),
        StandardCharsets.UTF_8);
  }

  /**
   * What copying one runfiles repository's outdated files took: their count and bytes, and the
   * time its copies spent creating parent directories and copying, summed over the virtual threads
   * that ran them at once.
   */
  private record RunfilesCopyMeasurement(
      String repository,
      LongAdder copiedFiles,
      LongAdder copiedBytes,
      LongAdder directoryCreationNanos,
      LongAdder fileCopyNanos) {

    RunfilesCopyMeasurement(String repository) {
      this(repository, new LongAdder(), new LongAdder(), new LongAdder(), new LongAdder());
    }

    void record(long bytes, long directoryCreation, long fileCopy) {
      copiedFiles.increment();
      copiedBytes.add(bytes);
      directoryCreationNanos.add(directoryCreation);
      fileCopyNanos.add(fileCopy);
    }
  }

  /** The runfiles repository, its first path segment, that holds {@code runfilesPath}. */
  private static String runfilesRepository(String runfilesPath) {
    int separator = runfilesPath.indexOf('/');
    return separator < 0 ? runfilesPath : runfilesPath.substring(0, separator);
  }

  /**
   * Logs how many of the staged files were outdated, and, largest repository first, the files and
   * megabytes each repository copied and the time its copies took.
   */
  private static void logRunfilesCopy(
      int outdatedFiles,
      int stagedFiles,
      long elapsedNanos,
      Collection<RunfilesCopyMeasurement> repositoryCopies) {
    long copiedBytes = repositoryCopies.stream().mapToLong(copy -> copy.copiedBytes().sum()).sum();
    double elapsedSeconds = elapsedNanos / 1e9;
    String repositories =
        repositoryCopies.stream()
            .sorted(
                Comparator.comparingLong((RunfilesCopyMeasurement copy) -> copy.copiedBytes().sum())
                    .reversed())
            .map(
                copy ->
                    String.format(
                        "%s: %d files, %.1f MB, %d ms creating directories, %d ms copying",
                        copy.repository(),
                        copy.copiedFiles().sum(),
                        copy.copiedBytes().sum() / 1e6,
                        copy.directoryCreationNanos().sum() / 1_000_000,
                        copy.fileCopyNanos().sum() / 1_000_000))
            .collect(Collectors.joining("; "));
    logPreparationPhase(
        String.format(
            "updated %d of %d staged files in %d ms, copying %.1f MB at %.1f MB/s (summed thread"
                + " times over %d at once) [%s]",
            outdatedFiles,
            stagedFiles,
            elapsedNanos / 1_000_000,
            copiedBytes / 1e6,
            elapsedSeconds > 0 ? copiedBytes / 1e6 / elapsedSeconds : 0.0,
            VirtualThreadFileOperations.CONCURRENT_FILE_OPERATIONS,
            repositories));
  }

  /** The digests {@code record} holds, or none when no synchronization finished before. */
  private static Map<String, String> readStagedFileDigestRecord(Path record) throws IOException {
    try {
      return readStagedFileDigests(record);
    } catch (NoSuchFileException unrecorded) {
      return Map.of();
    }
  }

  /** The {@code <runfiles path>\t<digest>} entries of {@code file}, by path. */
  private static Map<String, String> readStagedFileDigests(Path file) throws IOException {
    var digests = new HashMap<String, String>();
    for (Map.Entry<String, String> digest : TabSeparatedManifestReader.readEntries(file)) {
      digests.put(digest.getKey(), digest.getValue());
    }
    return Map.copyOf(digests);
  }

  /**
   * Publishes this action's directories to the runtime's session, or starts a session of their
   * own, and writes the request the runtime acts on.
   *
   * @param inputs the action's inputs
   * @param modules the action's dev modules: its session plan's, resolved in its runfiles
   * @param requestOutput where the request properties are written
   * @param runtimeJar the jar to write for the action that starts the runtime, or {@code null}
   * @throws Exception if the session cannot be prepared
   */
  public static void prepare(
      ActionInputs inputs,
      List<DevSession.Module> modules,
      Path requestOutput,
      RuntimeJarOutput runtimeJar)
      throws Exception {
    String structure = inputs.sessionPlan().structure();
    Path sessionRoot = inputs.runtimeDirectory().resolve(SESSIONS).resolve(structure);
    Path active = inputs.runtimeDirectory().resolve(ACTIVE_STRUCTURE);

    var request = new Properties();
    request.setProperty(SESSION, sessionRoot.toString());
    request.setProperty(STRUCTURE, structure);
    if (runtimeJar == null
        && Files.isRegularFile(active)
        && Files.readString(active).strip().equals(structure)
        && Files.isDirectory(sessionRoot)) {
      logPreparationPhase("publishing the dev modules as the session's next generation");
      DevSession.resume(sessionRoot, modules, false, inputs.moduleFileDigests()).publish();
      request.setProperty(OPERATION, HOT_RELOAD);
    } else {
      startSession(inputs, modules, sessionRoot, request, runtimeJar);
      request.setProperty(OPERATION, BOOTSTRAP);
    }
    try (OutputStream out = Files.newOutputStream(requestOutput)) {
      request.store(out, null);
    }
  }

  /**
   * Starts a session of its own for the action, and writes the runtime's jar when the action
   * starts the runtime.
   *
   * <p>The session's model is the action's, its test sources reduced to the test targets holding
   * the action's classes: the session plan's {@value DevSession#TEST_CLASSES} modules ({@link
   * DevSession#selectTestClassOutputs}). The session's first generation hard-links the modules'
   * files from their staged copies ({@link #synchronizeRuntimeRunfiles}).
   */
  private static void startSession(
      ActionInputs inputs,
      List<DevSession.Module> modules,
      Path sessionRoot,
      Properties request,
      RuntimeJarOutput runtimeJar)
      throws Exception {
    // AppMakerHelper and the Web Bundler write below the project's target directory, so the
    // project is a writable Maven-layout directory of the session's own.
    Path project = sessionRoot.resolve(PROJECT);
    DevSession session;
    BazelApplicationModel model;
    Map<String, Path> artifacts;
    // The dev modules are linked, and the project's directories created, while the model is read
    // and its staged artifacts located, and the runtime's jar written. DevSession.start replaces
    // the session's directory, so the project's directories inside it are created once it has.
    try (var sessionFiles = StructuredTaskScope.open()) {
      Subtask<DevSession> sessionStart =
          sessionFiles.fork(
              () -> {
                logPreparationPhase("linking the dev modules into the new session's first generation");
                DevSession started =
                    DevSession.start(sessionRoot, modules, false, inputs.moduleFileDigests());
                Files.createDirectories(project.resolve("src/main"));
                Files.createDirectories(project.resolve("target"));
                return started;
              });
      Subtask<SessionModel> modelRead =
          sessionFiles.fork(
              () -> {
                logPreparationPhase("reading the application model");
                BazelApplicationModel read = sessionModel(inputs);
                return new SessionModel(read, runtimeArtifactPaths(inputs, read, modules));
              });
      if (runtimeJar != null) {
        sessionFiles.fork(
            () -> {
              writeRuntimeJar(runtimeJar);
              return null;
            });
      }
      VirtualThreadFileOperations.joinFileOperations(sessionFiles);
      session = sessionStart.get();
      model = modelRead.get().model();
      artifacts = modelRead.get().stagedArtifacts();
    }
    logPreparationPhase("building the session's application model");
    ApplicationModel testModel =
        ExplicitApplicationModelBuilder.build(
            model,
            artifacts,
            new ExplicitApplicationModelBuilder.DevSessionPaths(
                session.classPaths(), session.writeHookJar()));
    Path serializedModel = sessionRoot.resolve("application-model.json");
    Path serializedContext = sessionRoot.resolve("dev-mode-context.dat");
    // The model, the test-mode context and the runtime's jar are written at once.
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
                    DevModeLauncher.ContinuousTests.inSession(session, testModel, testModel));
            try (var out = new ObjectOutputStream(Files.newOutputStream(serializedContext))) {
              out.writeObject(context);
            }
            return null;
          });
      VirtualThreadFileOperations.joinFileOperations(sessionOutputs);
    }
    request.setProperty(APPLICATION_MODEL, serializedModel.toString());
    request.setProperty(DEV_MODE_CONTEXT, serializedContext.toString());
  }

  /**
   * The test-mode build properties: the declared ones, Quarkus told to run only the application
   * module's tests (the other modules are its libraries), and continuous testing paused, since the
   * runtime runs exactly the tests each action selects.
   */
  static Map<String, String> testModeBuildProperties(Map<String, String> declared) {
    var properties = new LinkedHashMap<>(declared);
    properties.put("quarkus.test.only-test-application-module", "true");
    properties.put("quarkus.test.continuous-testing", "paused");
    return properties;
  }

  /**
   * Each path of the model's nodes that is not a dev module, mapped to the runtime's staged copy of
   * the file this action holds it in. The action's staged files hold exactly these files
   * (AssembleModelCommand, PlanTestSessionCommand), synchronized before the session is prepared,
   * so the copies are the same files. The action's artifact paths hold more than the nodes do,
   * such as the jars of workspace libraries whose nodes are their class directories; neither the
   * staged files nor the model covers those.
   */
  private static Map<String, Path> runtimeArtifactPaths(
      ActionInputs inputs, BazelApplicationModel model, List<DevSession.Module> modules)
      throws IOException {
    Set<String> modulePaths =
        modules.stream().map(DevSession.Module::modelPath).collect(Collectors.toSet());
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
    // The model builder resolves each staged copy, and fails for one the runtime did not stage.
    return Collections.unmodifiableSequencedMap(result);
  }

  /**
   * A new session's model and the runtime's staged copy of each of its artifacts that is no dev
   * module ({@link #runtimeArtifactPaths}).
   */
  private record SessionModel(BazelApplicationModel model, Map<String, Path> stagedArtifacts) {}

  /**
   * The action's validated TEST model with its test sources reduced to the session plan's {@value
   * DevSession#TEST_CLASSES} modules.
   */
  private static BazelApplicationModel sessionModel(ActionInputs inputs) throws Exception {
    BazelApplicationModel model = BazelApplicationModelReader.read(inputs.applicationModel());
    AugmentationExecutor.validateModelCompatibility(AugmentationMode.TEST, model);
    return DevSession.withTestClassOutputs(
        model,
        inputs.sessionPlan().modules().stream()
            .filter(module -> DevSession.TEST_CLASSES.equals(module.name()))
            .map(DevModuleDeclaration::modelPath)
            .toList());
  }

  /**
   * The identity of the model's structure: the model with each dev module's directory named by its
   * module. Two actions with the same identity differ only in what their directories hold.
   *
   * <p>The application's test sources are the selecting test target's own, so their source
   * directories, which no test-mode run reads (Bazel compiles every class), are left out. Their
   * output directories, one per test target when the model holds several ({@code
   * quarkus_test.test_application}), are all linked into the generation's one {@value
   * DevSession#TEST_CLASSES} directory, so the identity names that directory once.
   *
   * <p>The runtime key covers only what the runtime's JVM keeps, and a session reads every other
   * staged file: the model names a Bazel-built jar by one path whatever it holds, and the tests'
   * data are no model artifact. So the staged files' digests are part of the identity too, and a
   * change to one of them starts a new session.
   *
   * <p>A session's model lists each reloadable workspace dependency's files once, and its class
   * loaders find only those ({@link DevSession#reloadableDependencyPaths}). So the names of those
   * modules' files are part of the identity too: a build that adds or removes one, a frontend
   * bundle named by its content's hash say, starts a new session, while one that only changes
   * their contents switches the running session to its generation.
   *
   * <p>Model assembly computes the identity into the action's session plan ({@link
   * TestSessionPlan}).
   *
   * @param model the session's TEST model
   * @param modules the session's dev modules ({@link DevSession#sessionModuleDeclarations})
   * @param stagedFileDigests the runfiles path and digest of every staged file, one per line
   * @param reloadableDependencyFiles the path of every file in the model's reloadable workspace
   *     dependencies, one per line
   */
  public static String structureIdentity(
      BazelApplicationModel model,
      List<DevModuleDeclaration> modules,
      String stagedFileDigests,
      String reloadableDependencyFiles) {
    Map<String, String> names = new LinkedHashMap<>();
    for (DevModuleDeclaration module : modules) {
      names.put(module.modelPath(), "@module/" + module.name());
    }
    var nodes =
        model.nodes().stream()
            .map(
                node ->
                    new BazelApplicationModel.Node(
                        node.id(),
                        node.kind(),
                        node.coordinates(),
                        rename(node.paths(), names),
                        node.dependencies(),
                        node.classpath(),
                        node.workspaceModuleId(),
                        node.bazelLabel()))
            .toList();
    var workspaceModules =
        model.workspaceModules().stream()
            .map(
                module ->
                    new BazelApplicationModel.WorkspaceModule(
                        module.id(),
                        module.bazelLabel(),
                        module.moduleDir(),
                        module.buildDir(),
                        module.buildFile(),
                        module.sourceSets().stream()
                            .map(sourceSet -> canonicalSourceSet(sourceSet, names))
                            .toList(),
                        module.directDependencyIds(),
                        module.dependencyConstraints(),
                        module.testClasspathExclusions(),
                        module.additionalTestClasspathElements(),
                        module.parentId()))
            .toList();
    String canonical =
        BazelApplicationModelWriter.toJson(
            new BazelApplicationModel(
                model.schemaVersion(),
                model.producer(),
                model.quarkusVersion(),
                model.mode(),
                model.applicationId(),
                nodes,
                workspaceModules,
                model.platform()));
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(canonical.getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
      digest.update(stagedFileDigests.getBytes(StandardCharsets.UTF_8));
      digest.update((byte) 0);
      digest.update(reloadableDependencyFiles.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("JDK must support SHA-256", e);
    }
  }

  private static BazelApplicationModel.SourceSet canonicalSourceSet(
      BazelApplicationModel.SourceSet sourceSet, Map<String, String> names) {
    boolean testSources = "tests".equals(sourceSet.classifier());
    return new BazelApplicationModel.SourceSet(
        sourceSet.classifier(),
        testSources ? List.of() : sourceSet.sourceDirectories(),
        sourceSet.resourceDirectories(),
        rename(sourceSet.outputDirectories(), names).stream().distinct().toList(),
        sourceSet.generatedSourceDirectories(),
        sourceSet.generatedResourceDirectories());
  }

  private static List<String> rename(List<String> paths, Map<String, String> names) {
    return paths.stream().map(path -> names.getOrDefault(path, path)).toList();
  }

  /**
   * Writes the jar the runtime's JVM runs: its {@code Class-Path} is the dev jar's (the core
   * deployment jars, then the parent-first runtime artifacts), as model assembly computed it,
   * followed by the worker, whose class is the main class.
   *
   * @param runtimeJar the jar to write
   * @throws IOException if the jar cannot be written
   */
  private static void writeRuntimeJar(RuntimeJarOutput runtimeJar) throws IOException {
    logPreparationPhase("writing the runtime jar");
    String classPath =
        Stream.concat(runtimeJar.systemClassPath().stream(), Stream.of(runtimeJar.workerJar()))
            .map(jar -> jar.toAbsolutePath().normalize().toUri().toString())
            .collect(Collectors.joining(" "));
    var manifest = new Manifest();
    manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, runtimeJar.workerMainClass());
    manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, classPath);
    try (var out = new JarOutputStream(Files.newOutputStream(runtimeJar.output()), manifest)) {
      out.flush();
    }
  }
}
