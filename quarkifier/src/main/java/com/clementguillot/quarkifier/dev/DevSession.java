package com.clementguillot.quarkifier.dev;

import com.clementguillot.quarkifier.devhook.GenerationSwitch;
import com.clementguillot.quarkifier.file.TabSeparatedManifestReader;
import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel;
import com.clementguillot.quarkifier.model.transport.DevModuleDeclaration;
import io.quarkus.dev.spi.HotReplacementSetup;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import org.jboss.logging.Logger;

/**
 * The class directories a dev session runs from, kept apart from Bazel's outputs.
 *
 * <p>Bazel deletes an action's outputs before it runs the action again, so a library's class
 * directory in {@code bazel-out} is missing or half written for as long as its rebuild takes. The
 * application never reads it there. Each successful build is instead linked into a generation of
 * this session, {@code gen-<n>/<module>}, with one hard link per file: the generation keeps the
 * files when Bazel later deletes its own names for them, and copies nothing. Unchanged files keep
 * Bazel's modification times, so Quarkus finds changed exactly the classes the build changed.
 *
 * <p>Every module's class path is {@code current/<module>}. {@value GenerationSwitch#READY} names
 * the newest complete generation and {@value GenerationSwitch#CURRENT} the one the application
 * runs; the watcher only moves the first, and {@link GenerationSwitch} moves the second inside
 * Quarkus's scan.
 *
 * <p>With continuous testing, the tests are modules too ({@link #testModules}): their classes are
 * linked into each generation's {@value #TEST_CLASSES}, and the workspace artifacts only they reach
 * beside the application's, so a test run reads the same complete build the application does.
 */
public final class DevSession {

  private static final Logger LOGGER = Logger.getLogger(DevSession.class);
  private static final String GENERATION_PREFIX = "gen-";
  private static final String HOOK_JAR = "rules-quarkus-dev-session.jar";
  private static final String HOOK_SERVICE =
      "META-INF/services/" + HotReplacementSetup.class.getName();

  /** The directory of a generation holding the continuous tests' classes. */
  public static final String TEST_CLASSES = "test-classes";

  private static final String NO_CLASSES = "no-classes";

  /** The classifier of the application's test sources in a TEST model. */
  private static final String TEST_SOURCES = "tests";

  /**
   * One dev module: a reloadable workspace artifact of the model and the Bazel directory it is
   * built into.
   *
   * @param modelPath the artifact's path as the model holds it
   * @param name the module's directory name inside a generation
   * @param bazelDirectory the directory Bazel builds the artifact into
   */
  public record Module(String modelPath, String name, Path bazelDirectory) {}

  /**
   * The file of a generation recording the content digest of each file it was linked from, by
   * {@code <module name>/<path in the module>}: what the next generation compares its files with.
   */
  private static final String GENERATION_FILE_DIGESTS = ".file-digests";

  private final Path root;
  private final List<Module> modules;
  private final boolean copiesExpected;

  /** Each module file's content digest, by {@code <model path>/<path in the module>}; or none. */
  private final Map<String, String> moduleFileDigests;

  private int published;
  private final AtomicBoolean copyWarned = new AtomicBoolean();

  private DevSession(
      Path root, List<Module> modules, boolean copiesExpected, Map<String, String> moduleFileDigests) {
    this.root = root;
    this.modules = List.copyOf(modules);
    this.copiesExpected = copiesExpected;
    this.moduleFileDigests = Map.copyOf(moduleFileDigests);
  }

  /**
   * The model paths of {@code model}'s dev modules, as the model holds them: the application, every
   * reloadable workspace dependency, and the output directories of the application's test sources.
   * Nothing is resolved, so this answers for a model whose artifacts are not present.
   *
   * @param model an application model
   * @return the model paths, in model order
   */
  public static List<String> modulePaths(BazelApplicationModel model) {
    var result = new ArrayList<String>();
    for (BazelApplicationModel.Node node : model.nodes()) {
      if (isModule(model, node)) {
        result.add(singlePath(node));
      }
    }
    if (model.mode() == BazelApplicationModel.Mode.TEST) {
      result.addAll(testOutputDirectories(model));
    }
    return result;
  }

  /**
   * The directories of {@code model}'s reloadable workspace dependencies: its dev modules other
   * than the application and its test classes, in model order.
   *
   * <p>Quarkus reads these directories as the model's dependencies, whose content trees list their
   * files once for the model's lifetime ({@code ResolvedArtifactDependency.getContentTree}, {@code
   * DirectoryPathTree.getResourceNames}): a class loader a restart creates finds only files that
   * were there when the tree first listed them. The application and its test classes are
   * application roots, which every class loader lists afresh ({@code ClassPathElement.fromPath}).
   *
   * @param model the session's application model
   * @throws IllegalStateException if a module does not have exactly one path
   */
  public static List<String> reloadableDependencyPaths(BazelApplicationModel model) {
    var result = new ArrayList<String>();
    for (BazelApplicationModel.Node node : model.nodes()) {
      if (!model.applicationId().equals(node.id()) && isModule(model, node)) {
        result.add(singlePath(node));
      }
    }
    return result;
  }

  /**
   * The dev modules of {@code model}: the application and every reloadable workspace dependency,
   * exactly the artifacts Quarkus loads into its reloadable class loader.
   *
   * @param model the dev application model
   * @param artifactPaths each model artifact path to the file holding it here
   * @throws IOException if a module's directory cannot be resolved
   * @throws IllegalStateException if a module does not have exactly one path
   */
  public static List<Module> modules(
      BazelApplicationModel model, Map<String, Path> artifactPaths) throws IOException {
    return resolveModules(moduleDeclarations(model), artifactPaths);
  }

  /**
   * The dev modules of a session over {@code model}: its {@link #modules} and, with {@code
   * testModel}, the {@link #testModules} its tests add to them, every module's directory resolved
   * at once. A test-mode session's tests are its model's own.
   *
   * @param model the session's application model
   * @param testModel the TEST model of the session's tests, whose application is {@code model}'s,
   *     or {@code null} for none
   * @param artifactPaths each model artifact path to the file holding it here
   * @throws IOException if a module's directory cannot be resolved
   */
  public static List<Module> sessionModules(
      BazelApplicationModel model,
      BazelApplicationModel testModel,
      Map<String, Path> artifactPaths)
      throws IOException {
    return resolveModules(sessionModuleDeclarations(model, testModel), artifactPaths);
  }

  /**
   * The dev modules of a session over {@code model}, as {@link #sessionModules} gives them, before
   * their directories are resolved. Nothing is read, so this answers for a model whose artifacts
   * are not present.
   *
   * @param model the session's application model
   * @param testModel the TEST model of the session's tests, whose application is {@code model}'s,
   *     or {@code null} for none
   * @throws IllegalStateException if a module does not have exactly one path
   */
  public static List<DevModuleDeclaration> sessionModuleDeclarations(
      BazelApplicationModel model, BazelApplicationModel testModel) {
    List<DevModuleDeclaration> devModules = moduleDeclarations(model);
    var declarations = new ArrayList<>(devModules);
    if (testModel != null) {
      declarations.addAll(
          testModuleDeclarations(
              testModel,
              devModules.stream().map(DevModuleDeclaration::modelPath).collect(Collectors.toSet()),
              devModules.size()));
    }
    return List.copyOf(declarations);
  }

  /** The application's and every reloadable workspace dependency's module, in model order. */
  private static List<DevModuleDeclaration> moduleDeclarations(BazelApplicationModel model) {
    var result = new ArrayList<DevModuleDeclaration>();
    for (BazelApplicationModel.Node node : model.nodes()) {
      if (isModule(model, node)) {
        result.add(new DevModuleDeclaration(singlePath(node), moduleName(result.size(), node)));
      }
    }
    return result;
  }

  /**
   * The modules {@code testModel}'s tests add to the dev modules at {@code devPaths}: their test
   * classes, then every workspace artifact only the tests reach, numbered from {@code number}.
   */
  private static List<DevModuleDeclaration> testModuleDeclarations(
      BazelApplicationModel testModel, Set<String> devPaths, int number) {
    var result = new ArrayList<DevModuleDeclaration>();
    for (String output : testOutputDirectories(testModel)) {
      result.add(new DevModuleDeclaration(output, TEST_CLASSES));
    }
    int next = number;
    for (BazelApplicationModel.Node node : testModel.nodes()) {
      if (testModel.applicationId().equals(node.id()) || !isModule(testModel, node)) {
        continue;
      }
      String modelPath = singlePath(node);
      if (!devPaths.contains(modelPath)) {
        result.add(new DevModuleDeclaration(modelPath, moduleName(next++, node)));
      }
    }
    return result;
  }

  /**
   * The modules {@code declarations} name, each one's directory resolved on a virtual thread of its
   * own.
   *
   * @param declarations the modules, in session order
   * @param artifactPaths each model artifact path to the file holding it here
   * @throws IOException if a module's directory cannot be resolved
   */
  public static List<Module> resolveModules(
      List<DevModuleDeclaration> declarations, Map<String, Path> artifactPaths)
      throws IOException {
    var result = new ArrayList<Module>(declarations.size());
    VirtualThreadFileOperations.scatterAndGatherEachFile(
        declarations,
        declaration -> bazelDirectory(declaration.modelPath(), artifactPaths),
        (declaration, directory) ->
            result.add(new Module(declaration.modelPath(), declaration.name(), directory)));
    // The session's subtasks read the modules at once.
    return List.copyOf(result);
  }

  /**
   * The dev modules the continuous tests of {@code testModel} add to {@code devModules}: their test
   * classes, all in one {@value #TEST_CLASSES} directory, and every workspace artifact only the
   * tests reach.
   *
   * <p>Quarkus runs a module's tests from a single class directory, so the test targets' class
   * directories are merged into one. Two of them may hold the same file only with the same
   * content.
   *
   * @param testModel the TEST model of the continuous tests, whose application is the dev model's
   * @param devModules the dev model's modules
   * @param artifactPaths each model artifact path to the file holding it here
   * @throws IOException if a module's directory cannot be resolved
   * @throws IllegalStateException if a test-only module does not have exactly one path
   */
  public static List<Module> testModules(
      BazelApplicationModel testModel, List<Module> devModules, Map<String, Path> artifactPaths)
      throws IOException {
    return resolveModules(
        testModuleDeclarations(
            testModel,
            devModules.stream().map(Module::modelPath).collect(Collectors.toSet()),
            devModules.size()),
        artifactPaths);
  }

  /** The output directories of the application's test sources in {@code testModel}. */
  private static List<String> testOutputDirectories(BazelApplicationModel testModel) {
    String workspaceId = applicationWorkspaceModuleId(testModel);
    return testModel.workspaceModules().stream()
        .filter(module -> module.id().equals(workspaceId))
        .flatMap(module -> module.sourceSets().stream())
        .filter(sourceSet -> TEST_SOURCES.equals(sourceSet.classifier()))
        .flatMap(sourceSet -> sourceSet.outputDirectories().stream())
        .toList();
  }

  /**
   * {@code testModel} with its application's test sources reduced to the output directories that
   * hold one of {@code testClasses}.
   *
   * <p>A model whose test sources are every test target of a suite ({@code
   * quarkus_test.test_application}) gives each target the suite's one module structure, but Quarkus's
   * test discovery loads every {@code @QuarkusTest} class of the test classes it is given, and
   * augments an application for each test profile among them, before it applies the run's class
   * selection ({@code JunitTestRunner.discoverTestClasses}, {@code FacadeClassLoader}). A test
   * action runs its own classes only, so its session's test classes are the test targets that hold
   * them. The structure stays the suite's: {@link ResidentTestRuntimeSession#structureIdentity} names the
   * test classes once, however many test targets they come from.
   *
   * @param testModel the action's TEST model
   * @param testClasses the fully qualified names of the classes the action runs
   * @param artifactPaths each model artifact path to the file holding it here
   * @throws IOException if a test output directory cannot be resolved, or no test target holds one
   *     of {@code testClasses}
   */
  public static BazelApplicationModel selectTestClassOutputs(
      BazelApplicationModel testModel,
      Collection<String> testClasses,
      Map<String, Path> artifactPaths)
      throws IOException {
    // Each test target's class file of each selected class is looked for on a virtual thread of
    // its own.
    var candidates = new ArrayList<TestClassFile>();
    for (String output : testOutputDirectories(testModel)) {
      Path classes = artifactPaths.getOrDefault(output, Path.of(output));
      for (String testClass : testClasses) {
        candidates.add(
            new TestClassFile(
                output, testClass, classes.resolve(testClass.replace('.', '/') + ".class")));
      }
    }
    Set<TestClassFile> heldClassFiles = ConcurrentHashMap.newKeySet();
    VirtualThreadFileOperations.applyToEachFile(
        candidates,
        candidate -> {
          if (Files.isRegularFile(candidate.file())) {
            heldClassFiles.add(candidate);
          }
        });
    Set<String> unheldClasses = new LinkedHashSet<>(testClasses);
    Set<String> holdingOutputs = new HashSet<>();
    for (TestClassFile held : heldClassFiles) {
      unheldClasses.remove(held.testClass());
      holdingOutputs.add(held.output());
    }
    if (!unheldClasses.isEmpty()) {
      throw new IOException(
          "No test target of the application's test sources holds the selected test classes "
              + unheldClasses);
    }
    return withTestClassOutputs(testModel, holdingOutputs);
  }

  /**
   * {@code testModel} with its application's test sources reduced to {@code testClassOutputs}, the
   * output directories {@link #selectTestClassOutputs} selected.
   *
   * @param testModel the action's TEST model
   * @param testClassOutputs the model paths of the selected test targets' output directories
   */
  public static BazelApplicationModel withTestClassOutputs(
      BazelApplicationModel testModel, Collection<String> testClassOutputs) {
    String workspaceId = applicationWorkspaceModuleId(testModel);
    Set<String> holdingOutputs = Set.copyOf(testClassOutputs);
    var workspaceModules = new ArrayList<BazelApplicationModel.WorkspaceModule>();
    for (BazelApplicationModel.WorkspaceModule module : testModel.workspaceModules()) {
      if (!module.id().equals(workspaceId)) {
        workspaceModules.add(module);
        continue;
      }
      var sourceSets = new ArrayList<BazelApplicationModel.SourceSet>();
      for (BazelApplicationModel.SourceSet sourceSet : module.sourceSets()) {
        if (!TEST_SOURCES.equals(sourceSet.classifier())) {
          sourceSets.add(sourceSet);
          continue;
        }
        List<String> selectedOutputs =
            sourceSet.outputDirectories().stream().filter(holdingOutputs::contains).toList();
        sourceSets.add(
            new BazelApplicationModel.SourceSet(
                sourceSet.classifier(),
                sourceSet.sourceDirectories(),
                sourceSet.resourceDirectories(),
                selectedOutputs,
                sourceSet.generatedSourceDirectories(),
                sourceSet.generatedResourceDirectories()));
      }
      workspaceModules.add(
          new BazelApplicationModel.WorkspaceModule(
              module.id(),
              module.bazelLabel(),
              module.moduleDir(),
              module.buildDir(),
              module.buildFile(),
              sourceSets,
              module.directDependencyIds(),
              module.dependencyConstraints(),
              module.testClasspathExclusions(),
              module.additionalTestClasspathElements(),
              module.parentId()));
    }
    return new BazelApplicationModel(
        testModel.schemaVersion(),
        testModel.producer(),
        testModel.quarkusVersion(),
        testModel.mode(),
        testModel.applicationId(),
        testModel.nodes(),
        workspaceModules,
        testModel.platform());
  }

  /** Where test target {@code output} would hold the class file of {@code testClass}. */
  private record TestClassFile(String output, String testClass, Path file) {}

  /** The workspace module of {@code testModel}'s application. */
  private static String applicationWorkspaceModuleId(BazelApplicationModel testModel) {
    return testModel.nodes().stream()
        .filter(node -> testModel.applicationId().equals(node.id()))
        .findFirst()
        .orElseThrow()
        .workspaceModuleId();
  }

  private static String singlePath(BazelApplicationModel.Node node) {
    if (node.paths().size() != 1) {
      throw new IllegalStateException(
          "Dev module "
              + node.id()
              + " must resolve to exactly one class directory, got "
              + node.paths());
    }
    return node.paths().get(0);
  }

  private static String moduleName(int number, BazelApplicationModel.Node node) {
    return String.format(
        "%03d-%s", number, node.coordinates().artifactId().replaceAll("[^A-Za-z0-9._-]", "_"));
  }

  private static Path bazelDirectory(String modelPath, Map<String, Path> artifactPaths)
      throws IOException {
    Path found = artifactPaths.getOrDefault(modelPath, Path.of(modelPath));
    return found.toAbsolutePath().normalize().toRealPath();
  }

  private static boolean isModule(BazelApplicationModel model, BazelApplicationModel.Node node) {
    if (model.applicationId().equals(node.id())) {
      return true;
    }
    var facts = node.classpath();
    return node.workspaceModuleId() != null
        && facts.runtimeClasspath()
        && facts.reloadable()
        && "jar".equals(node.coordinates().type());
  }

  /**
   * Starts a session in {@code root}, replacing anything there, with the modules' current Bazel
   * outputs as its first generation, both ready and current.
   *
   * @param root the session directory
   * @param modules the dev modules
   * @return the session
   * @throws IOException if the first generation cannot be linked
   */
  public static DevSession start(Path root, List<Module> modules) throws IOException {
    return start(root, modules, false);
  }

  /**
   * Starts a session as {@link #start(Path, List)} does.
   *
   * @param copiesExpected whether the modules' directories are known to be on another file system
   *     than the session, so that copying rather than linking them is no cause for a warning
   */
  public static DevSession start(Path root, List<Module> modules, boolean copiesExpected)
      throws IOException {
    return start(root, modules, copiesExpected, Map.of());
  }

  /**
   * Starts a session as {@link #start(Path, List, boolean)} does, recording the content digest of
   * each file of its first generation.
   *
   * @param moduleFileDigests each module file's content digest, as Bazel knows it, by {@code <model
   *     path>/<path in the module>}: a later generation links a file whose digest is the same from
   *     the generation before it without reading either copy
   */
  public static DevSession start(
      Path root, List<Module> modules, boolean copiesExpected, Map<String, String> moduleFileDigests)
      throws IOException {
    VirtualThreadFileOperations.deleteTree(root);
    Files.createDirectories(root);
    var session =
        new DevSession(
            root.toAbsolutePath().normalize(), modules, copiesExpected, moduleFileDigests);
    Files.createDirectories(session.testTrigger());
    Files.createDirectories(session.noClasses());
    Path first = session.link(0).getFileName();
    Files.createSymbolicLink(session.root.resolve(GenerationSwitch.CURRENT), first);
    Files.createSymbolicLink(session.root.resolve(GenerationSwitch.READY), first);
    return session;
  }

  /**
   * Resumes the session another process started in {@code root}, to publish the next generations
   * from {@code modules}: the same module names, built into directories of their own.
   *
   * @param root the session directory
   * @param modules the dev modules, named as the session's are
   * @param copiesExpected as for {@link #start(Path, List, boolean)}
   * @return the session
   * @throws IOException if the session has no published generation
   */
  public static DevSession resume(Path root, List<Module> modules, boolean copiesExpected)
      throws IOException {
    return resume(root, modules, copiesExpected, Map.of());
  }

  /**
   * Resumes a session as {@link #resume(Path, List, boolean)} does, with the content digests of
   * the modules' files ({@link #start(Path, List, boolean, Map)}).
   */
  public static DevSession resume(
      Path root, List<Module> modules, boolean copiesExpected, Map<String, String> moduleFileDigests)
      throws IOException {
    var session =
        new DevSession(
            root.toAbsolutePath().normalize(), modules, copiesExpected, moduleFileDigests);
    OptionalInt ready =
        generationNumber(Files.readSymbolicLink(session.root.resolve(GenerationSwitch.READY)));
    if (ready.isEmpty()) {
      throw new IOException("Dev session " + root + " has no published generation");
    }
    session.published = ready.getAsInt();
    return session;
  }

  /** The session directory. */
  public Path root() {
    return root;
  }

  /** The directories Bazel builds the modules into, which the session only reads. */
  public List<Path> bazelDirectories() {
    return modules.stream().map(Module::bazelDirectory).distinct().toList();
  }

  /**
   * The directory {@link GenerationSwitch} writes to whenever it moves {@value
   * GenerationSwitch#CURRENT}: the continuous tests' source directory, which Quarkus watches to
   * know when to look for changed classes and run the tests again.
   */
  public Path testTrigger() {
    return root.resolve(GenerationSwitch.TEST_TRIGGER);
  }

  /** An empty directory: the main classes of a module only the continuous tests reach. */
  public Path noClasses() {
    return root.resolve(NO_CLASSES);
  }

  /** The continuous tests' class directory in the current generation. */
  public Path testClasses() {
    return root.resolve(GenerationSwitch.CURRENT).resolve(TEST_CLASSES);
  }

  /** Each module's model path to the class path the application reads it from. */
  public Map<String, Path> classPaths() {
    var result = new LinkedHashMap<String, Path>();
    for (Module module : modules) {
      result.put(
          module.modelPath(), root.resolve(GenerationSwitch.CURRENT).resolve(module.name()));
    }
    return result;
  }

  /**
   * Links the modules' Bazel outputs, as the last build left them, into a new generation and marks
   * it ready. Called only once a build has finished, so nothing is writing them.
   *
   * <p>Generations older than the one before the application's current one are deleted; the
   * current one, and any published since, stay until the application has moved past them.
   *
   * @throws IOException if the generation cannot be linked or published
   */
  public synchronized void publish() throws IOException {
    int next = published + 1;
    Path generation = link(next).getFileName();
    Path pending = root.resolve(GenerationSwitch.READY + ".next");
    Files.deleteIfExists(pending);
    Files.createSymbolicLink(pending, generation);
    Files.move(
        pending, root.resolve(GenerationSwitch.READY), StandardCopyOption.ATOMIC_MOVE);
    published = next;
    prune();
  }

  /**
   * Writes the jar that installs {@link GenerationSwitch} into the dev application: the class and
   * the service file Quarkus's {@link java.util.ServiceLoader} finds it by.
   *
   * @return the jar
   * @throws IOException if the jar cannot be written
   */
  public Path writeHookJar() throws IOException {
    Path jar = root.resolve(HOOK_JAR);
    String entry = GenerationSwitch.class.getName().replace('.', '/') + ".class";
    try (InputStream bytes = GenerationSwitch.class.getClassLoader().getResourceAsStream(entry);
        var out = new JarOutputStream(Files.newOutputStream(jar))) {
      if (bytes == null) {
        throw new IOException("Cannot read " + entry);
      }
      out.putNextEntry(new ZipEntry(entry));
      bytes.transferTo(out);
      out.closeEntry();
      out.putNextEntry(new ZipEntry(HOOK_SERVICE));
      out.write((GenerationSwitch.class.getName() + "\n").getBytes(StandardCharsets.UTF_8));
      out.closeEntry();
    }
    return jar;
  }

  /** Links every module's Bazel directory into generation {@code number}. */
  private Path link(int number) throws IOException {
    Path generation = root.resolve(GENERATION_PREFIX + number);
    // The generation before, which publish() never prunes: the newest one Quarkus may have read.
    Path previous = number == 0 ? null : root.resolve(GENERATION_PREFIX + (number - 1));
    VirtualThreadFileOperations.deleteTree(generation);
    Map<String, String> previousDigests =
        previous == null ? Map.of() : readGenerationFileDigests(previous);
    Map<String, String> generationDigests = new ConcurrentHashMap<>();
    // Every module is listed in one listing of all their trees; files are kept in module order.
    // A symbolic link in a module is followed: linking the link itself would lead back into
    // Bazel's outputs.
    List<VirtualThreadFileOperations.TreeListing> trees =
        VirtualThreadFileOperations.listTrees(
            modules.stream().map(Module::bazelDirectory).toList(), true);
    // Modules that share a directory, as the continuous tests' class directories do, are merged
    // into it: the first module's file is linked, and another module's file at the same path must
    // have its content.
    Set<Path> generationDirectories = new LinkedHashSet<>();
    Set<Path> linkedFiles = new HashSet<>();
    List<GenerationEntry> generationEntries = new ArrayList<>();
    List<ModuleFile> mergedFiles = new ArrayList<>();
    for (int index = 0; index < modules.size(); index++) {
      Module module = modules.get(index);
      Path source = module.bazelDirectory();
      Path target = generation.resolve(module.name());
      Path previousDirectory = previous == null ? null : previous.resolve(module.name());
      for (Path directory : trees.get(index).directories()) {
        Path generationDirectory = target.resolve(source.relativize(directory).toString());
        if (generationDirectories.add(generationDirectory)) {
          generationEntries.add(new GenerationDirectory(generationDirectory));
        }
      }
      for (Path file : trees.get(index).files()) {
        Path link = target.resolve(source.relativize(file).toString());
        ModuleFile moduleFile = new ModuleFile(module, file, link, previousDirectory);
        if (linkedFiles.add(link)) {
          generationEntries.add(moduleFile);
        } else {
          mergedFiles.add(moduleFile);
        }
      }
    }
    // Each directory is created and each file linked on a virtual thread of its own; a file's
    // thread creates the file's directory first, which tolerates the directory's own thread.
    VirtualThreadFileOperations.applyToEachFile(
        generationEntries,
        entry -> {
          switch (entry) {
            case GenerationDirectory directory -> Files.createDirectories(directory.path());
            case ModuleFile moduleFile -> {
              Files.createDirectories(moduleFile.link().getParent());
              linkFile(moduleFile, previousDigests, generationDigests);
            }
          }
        });
    VirtualThreadFileOperations.applyToEachFile(mergedFiles, DevSession::checkMergedFile);
    if (!moduleFileDigests.isEmpty()) {
      Files.write(
          generation.resolve(GENERATION_FILE_DIGESTS),
          new TreeMap<>(generationDigests)
              .entrySet().stream().map(entry -> entry.getKey() + "\t" + entry.getValue()).toList(),
          StandardCharsets.UTF_8);
    }
    return generation;
  }

  /** What a new generation holds: a directory of a module, or a file linked from one. */
  private sealed interface GenerationEntry permits GenerationDirectory, ModuleFile {}

  /** A directory of a module, created in the new generation even when it holds no file. */
  private record GenerationDirectory(Path path) implements GenerationEntry {}

  /** The file digests {@code generation} recorded ({@link #GENERATION_FILE_DIGESTS}), or none. */
  private static Map<String, String> readGenerationFileDigests(Path generation)
      throws IOException {
    Path record = generation.resolve(GENERATION_FILE_DIGESTS);
    if (!Files.isRegularFile(record)) {
      return Map.of();
    }
    var digests = new HashMap<String, String>();
    for (Map.Entry<String, String> digest : TabSeparatedManifestReader.readEntries(record)) {
      digests.put(digest.getKey(), digest.getValue());
    }
    return Map.copyOf(digests);
  }

  /**
   * One file of a module and where the new generation holds it.
   *
   * @param module the module
   * @param file the file in the module's Bazel directory
   * @param link the file's path in the new generation
   * @param previousDirectory the module's directory in the previous generation, or {@code null}
   */
  private record ModuleFile(Module module, Path file, Path link, Path previousDirectory)
      implements GenerationEntry {

    /** The file's path in its module. */
    Path relative() {
      return module.bazelDirectory().relativize(file);
    }

    /** The file itself, a symbolic link in the module followed. */
    Path existing() throws IOException {
      return Files.isSymbolicLink(file) ? file.toRealPath() : file;
    }
  }

  /**
   * Hard-links one module file into the new generation, on a virtual thread of its own ({@link
   * VirtualThreadFileOperations}): the test-mode runtime's modules hold thousands of class files
   * that must be copied out of the action's workspace one by one ({@link #linkOrCopy}).
   *
   * <p>A file with the content it had in the previous generation is linked from there instead.
   * Bazel writes a rebuilt target's whole class directory again, so every file of it is new to the
   * file system, but Quarkus tells a changed file by its modification time: linking the new copy
   * would present the whole target as changed, and a resource among it, the target's {@code
   * beans.xml} say, restarts the application even when only one method body changed. A session
   * given its files' digests ({@link #start(Path, List, boolean, Map)}) tells an unchanged file by
   * the digest the previous generation recorded for it, reading neither copy.
   *
   * @param previousDigests the file digests the previous generation recorded
   * @param generationDigests where the new generation's file digests are collected
   */
  private void linkFile(
      ModuleFile moduleFile,
      Map<String, String> previousDigests,
      Map<String, String> generationDigests)
      throws IOException {
    if (!Files.isRegularFile(moduleFile.file())) {
      throw new IOException("Not a regular file in a class directory: " + moduleFile.file());
    }
    Path relative = moduleFile.relative();
    String generationFile = moduleFile.module().name() + "/" + relative;
    String digest = moduleFileDigests.get(moduleFile.module().modelPath() + "/" + relative);
    if (digest != null) {
      generationDigests.put(generationFile, digest);
    }
    linkOrCopy(
        unchanged(
            moduleFile.existing(),
            moduleFile.previousDirectory(),
            relative,
            digest,
            previousDigests.get(generationFile)),
        moduleFile.link());
  }

  /** Checks that a merged module's file has the content another module put at its path. */
  private static void checkMergedFile(ModuleFile moduleFile) throws IOException {
    Path existing = moduleFile.existing();
    if (Files.mismatch(existing, moduleFile.link()) != -1L) {
      throw new IOException(
          "Two dev modules hold "
              + moduleFile.relative()
              + " with different content; the second is "
              + existing);
    }
  }

  /**
   * The previous generation's copy of {@code relative} when it holds {@code existing}'s content,
   * otherwise {@code existing}. With both generations' digests of the file, equal digests tell;
   * without them, a file Bazel did not write again is the previous copy itself, which costs no
   * comparison, and any other is compared byte by byte.
   *
   * @param digest the file's digest in this generation, or {@code null} for none
   * @param previousDigest the file's digest the previous generation recorded, or {@code null}
   */
  private static Path unchanged(
      Path existing, Path previous, Path relative, String digest, String previousDigest)
      throws IOException {
    if (previous == null) {
      return existing;
    }
    Path kept = previous.resolve(relative.toString());
    if (!Files.isRegularFile(kept, LinkOption.NOFOLLOW_LINKS)) {
      return existing;
    }
    if (digest != null && previousDigest != null) {
      return digest.equals(previousDigest) ? kept : existing;
    }
    return Files.isSameFile(existing, kept) || Files.mismatch(existing, kept) == -1L
        ? kept
        : existing;
  }

  /**
   * Hard-links {@code existing}, copying it across file systems with its attributes, its
   * modification time among them.
   *
   * <p>A session whose modules are known to be on another file system copies their files without
   * first trying a link that cannot succeed; a file of its own previous generation is still linked.
   */
  private void linkOrCopy(Path existing, Path link) throws IOException {
    if (copiesExpected && !existing.startsWith(root)) {
      Files.copy(existing, link, StandardCopyOption.COPY_ATTRIBUTES);
      return;
    }
    try {
      Files.createLink(link, existing);
    } catch (FileSystemException | UnsupportedOperationException e) {
      if (!copiesExpected && copyWarned.compareAndSet(false, true)) {
        LOGGER.warnf(
            "[hot-reload] Copying class files into %s, which cannot hard-link %s (%s). Put the"
                + " dev output directory on the file system of Bazel's output base to link them.",
            root,
            existing,
            e.getMessage());
      }
      Files.copy(existing, link, StandardCopyOption.COPY_ATTRIBUTES);
    }
  }

  /** Deletes the generations older than the one before the current one. */
  private void prune() throws IOException {
    OptionalInt current = generationNumber(Files.readSymbolicLink(root.resolve(GenerationSwitch.CURRENT)));
    if (current.isEmpty()) {
      return;
    }
    List<Path> prunedGenerations;
    try (Stream<Path> entries = Files.list(root)) {
      prunedGenerations =
          entries
              .filter(
                  entry -> {
                    OptionalInt number = generationNumber(entry.getFileName());
                    return number.isPresent() && number.getAsInt() < current.getAsInt() - 1;
                  })
              .toList();
    }
    VirtualThreadFileOperations.deleteTrees(prunedGenerations);
  }

  private static OptionalInt generationNumber(Path name) {
    String value = name.toString();
    if (!value.startsWith(GENERATION_PREFIX)) {
      return OptionalInt.empty();
    }
    try {
      return OptionalInt.of(Integer.parseInt(value.substring(GENERATION_PREFIX.length())));
    } catch (NumberFormatException e) {
      return OptionalInt.empty();
    }
  }
}
