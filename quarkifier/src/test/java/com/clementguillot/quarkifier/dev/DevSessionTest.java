package com.clementguillot.quarkifier.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.clementguillot.quarkifier.devhook.GenerationSwitch;
import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel;
import com.clementguillot.quarkifier.model.transport.DevModuleDeclaration;
import io.quarkus.dev.spi.HotReplacementSetup;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unit tests for {@link DevSession}. */
class DevSessionTest {

  @TempDir Path tempDir;

  /** A Bazel class directory holding {@code my/App.class} with {@code content}. */
  private Path bazelDirectory(String name, String content) throws Exception {
    Path directory = Files.createDirectories(tempDir.resolve("bazel-out").resolve(name));
    Files.createDirectories(directory.resolve("my"));
    Files.writeString(directory.resolve("my/App.class"), content);
    return directory;
  }

  /** Rebuilds a Bazel directory as Bazel does: deletes its outputs, then writes new files. */
  private static void rebuild(Path directory, String content) throws Exception {
    VirtualThreadFileOperations.deleteTree(directory);
    Files.createDirectories(directory.resolve("my"));
    Files.writeString(directory.resolve("my/App.class"), content);
  }

  private DevSession start(Path bazelDirectory) throws Exception {
    return DevSession.start(
        tempDir.resolve("session"),
        List.of(new DevSession.Module("bazel-out/app", "000-app", bazelDirectory)));
  }

  private static String read(Path file) throws Exception {
    return Files.readString(file, StandardCharsets.UTF_8);
  }

  @Test
  void start_linksTheFirstGenerationAndMakesItCurrentAndReady() throws Exception {
    Path bazel = bazelDirectory("app", "v0");

    DevSession session = start(bazel);

    Path root = session.root();
    assertEquals(Path.of("gen-0"), Files.readSymbolicLink(root.resolve(GenerationSwitch.CURRENT)));
    assertEquals(Path.of("gen-0"), Files.readSymbolicLink(root.resolve(GenerationSwitch.READY)));
    Path linked = root.resolve("gen-0/000-app/my/App.class");
    assertTrue(Files.isSameFile(bazel.resolve("my/App.class"), linked), "a hard link, not a copy");
  }

  @Test
  void publish_linksAFileBazelGivesTheSameDigestFromThePreviousGenerationWithoutReadingIt()
      throws Exception {
    Path bazel = bazelDirectory("app", "v0");
    Files.writeString(bazel.resolve("my/Other.class"), "o0");
    var modules = List.of(new DevSession.Module("bazel-out/app", "000-app", bazel));
    Path root = tempDir.resolve("session");
    DevSession.start(
        root,
        modules,
        false,
        Map.of("bazel-out/app/my/App.class", "a/2", "bazel-out/app/my/Other.class", "o/2"));

    // The next action's App.class has the digest the session recorded: its bytes, which differ
    // here, are not compared, so the previous generation's file is linked. Other.class's digest
    // changed: it is linked anew.
    rebuild(bazel, "v1");
    Files.writeString(bazel.resolve("my/Other.class"), "o1");
    DevSession.resume(
            root,
            modules,
            false,
            Map.of("bazel-out/app/my/App.class", "a/2", "bazel-out/app/my/Other.class", "p/2"))
        .publish();

    assertTrue(
        Files.isSameFile(
            root.resolve("gen-0/000-app/my/App.class"), root.resolve("gen-1/000-app/my/App.class")));
    assertEquals("v0", read(root.resolve("gen-1/000-app/my/App.class")));
    assertEquals("o1", read(root.resolve("gen-1/000-app/my/Other.class")));
    assertEquals(
        List.of("000-app/my/App.class\ta/2", "000-app/my/Other.class\tp/2"),
        Files.readAllLines(root.resolve("gen-1/.file-digests")));
  }

  @Test
  void classPaths_runThroughTheCurrentLink() throws Exception {
    DevSession session = start(bazelDirectory("app", "v0"));

    Path classPath = session.classPaths().get("bazel-out/app");

    assertEquals(session.root().resolve("current/000-app"), classPath);
    assertEquals("v0", read(classPath.resolve("my/App.class")));
  }

  @Test
  void aGenerationKeepsItsFilesWhenBazelDeletesAndRewritesTheOutputs() throws Exception {
    Path bazel = bazelDirectory("app", "v0");
    DevSession session = start(bazel);

    rebuild(bazel, "v1");
    session.publish();

    assertEquals("v0", read(session.root().resolve("gen-0/000-app/my/App.class")));
    assertEquals("v1", read(session.root().resolve("gen-1/000-app/my/App.class")));
  }

  @Test
  void publish_marksTheGenerationReadyButLeavesTheApplicationOnItsCurrentOne() throws Exception {
    Path bazel = bazelDirectory("app", "v0");
    DevSession session = start(bazel);

    rebuild(bazel, "v1");
    session.publish();

    Path root = session.root();
    assertEquals(Path.of("gen-1"), Files.readSymbolicLink(root.resolve(GenerationSwitch.READY)));
    assertEquals(Path.of("gen-0"), Files.readSymbolicLink(root.resolve(GenerationSwitch.CURRENT)));
    assertEquals("v0", read(session.classPaths().get("bazel-out/app").resolve("my/App.class")));
    assertFalse(Files.exists(root.resolve(GenerationSwitch.READY + ".next"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
  }

  @Test
  void publish_keepsTheFilesARebuildWroteAgainUnchanged() throws Exception {
    Path bazel = bazelDirectory("app", "v0");
    Files.createDirectories(bazel.resolve("META-INF"));
    Files.writeString(bazel.resolve("META-INF/beans.xml"), "");
    DevSession session = start(bazel);
    Path root = session.root();
    FileTime linked = Files.getLastModifiedTime(root.resolve("gen-0/000-app/META-INF/beans.xml"));

    // Bazel writes the rebuilt target's whole directory again: beans.xml is a new file with the
    // same content and a later time, App.class a new file with new content.
    rebuild(bazel, "v1");
    Files.createDirectories(bazel.resolve("META-INF"));
    Files.writeString(bazel.resolve("META-INF/beans.xml"), "");
    Files.setLastModifiedTime(
        bazel.resolve("META-INF/beans.xml"), FileTime.fromMillis(linked.toMillis() + 60_000));
    session.publish();

    Path beans = root.resolve("gen-1/000-app/META-INF/beans.xml");
    assertTrue(Files.isSameFile(root.resolve("gen-0/000-app/META-INF/beans.xml"), beans));
    assertEquals(linked, Files.getLastModifiedTime(beans), "Quarkus must not see it changed");
    Path app = root.resolve("gen-1/000-app/my/App.class");
    assertTrue(Files.isSameFile(bazel.resolve("my/App.class"), app));
    assertEquals("v1", read(app));
  }

  @Test
  void aLinkedFileKeepsBazelsModificationTime() throws Exception {
    Path bazel = bazelDirectory("app", "v0");
    FileTime built = FileTime.fromMillis(1_700_000_000_000L);
    Files.setLastModifiedTime(bazel.resolve("my/App.class"), built);

    DevSession session = start(bazel);

    assertEquals(
        built, Files.getLastModifiedTime(session.root().resolve("gen-0/000-app/my/App.class")));
  }

  @Test
  void aSymbolicLinkInTheClassDirectoryIsLinkedAsTheFileItNames() throws Exception {
    Path bazel = bazelDirectory("app", "v0");
    Path elsewhere = Files.writeString(tempDir.resolve("Other.class"), "other");
    Files.createSymbolicLink(bazel.resolve("my/Other.class"), elsewhere);

    DevSession session = start(bazel);

    Path linked = session.root().resolve("gen-0/000-app/my/Other.class");
    assertFalse(Files.isSymbolicLink(linked), "a link back into Bazel's outputs would not hold");
    assertTrue(Files.isSameFile(elsewhere, linked));
  }

  @Test
  void publish_keepsTheCurrentGenerationAndTheOneBeforeIt() throws Exception {
    Path bazel = bazelDirectory("app", "v0");
    DevSession session = start(bazel);
    Path root = session.root();
    session.publish();
    session.publish();
    GenerationSwitch.switchToReady(root); // the application runs gen-2

    session.publish();

    assertFalse(Files.exists(root.resolve("gen-0")));
    assertTrue(Files.exists(root.resolve("gen-1")));
    assertTrue(Files.exists(root.resolve("gen-2")));
    assertTrue(Files.exists(root.resolve("gen-3")));
  }

  @Test
  void publish_keepsGenerationsTheApplicationHasNotReachedYet() throws Exception {
    DevSession session = start(bazelDirectory("app", "v0"));
    Path root = session.root();

    session.publish();
    session.publish();
    session.publish();

    for (int number = 0; number <= 3; number++) {
      assertTrue(Files.exists(root.resolve("gen-" + number)), "gen-" + number);
    }
  }

  @Test
  void start_replacesAPreviousSession() throws Exception {
    Path stale = Files.createDirectories(tempDir.resolve("session/gen-7"));

    start(bazelDirectory("app", "v0"));

    assertFalse(Files.exists(stale));
  }

  @Test
  void writeHookJar_holdsTheSwitchAndTheServiceFileOnly() throws Exception {
    DevSession session = start(bazelDirectory("app", "v0"));

    Path jar = session.writeHookJar();

    try (var file = new JarFile(jar.toFile())) {
      var names = new ArrayList<String>();
      file.stream().forEach(entry -> names.add(entry.getName()));
      String service = "META-INF/services/" + HotReplacementSetup.class.getName();
      assertEquals(
          List.of(GenerationSwitch.class.getName().replace('.', '/') + ".class", service), names);
      assertEquals(
          GenerationSwitch.class.getName() + "\n",
          new String(file.getInputStream(file.getEntry(service)).readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void theSwitchIsOneClassSoTheHookJarIsComplete() {
    // The hook jar carries GenerationSwitch.class alone; a nested or anonymous class would be
    // missing from it at run time.
    assertEquals(0, GenerationSwitch.class.getDeclaredClasses().length);
    assertEquals(
        null,
        GenerationSwitch.class.getResource(GenerationSwitch.class.getSimpleName() + "$1.class"));
  }

  // ---- module selection ----

  private static BazelApplicationModel.Node node(
      String id, String type, boolean reloadable, String workspaceModuleId, List<String> paths) {
    return new BazelApplicationModel.Node(
        id,
        BazelApplicationModel.NodeKind.WORKSPACE,
        new BazelApplicationModel.ArtifactCoordinates("test", id, "", type, "1.0"),
        paths,
        List.of(),
        new BazelApplicationModel.ClasspathFacts(false, true, false, false, false, reloadable, false),
        workspaceModuleId,
        "//:" + id);
  }

  private static BazelApplicationModel model(List<BazelApplicationModel.Node> nodes) {
    return new BazelApplicationModel(
        BazelApplicationModel.SCHEMA_VERSION,
        new BazelApplicationModel.Producer("test", "1"),
        com.clementguillot.quarkifier.QuarkifierVersionProvider.targetedQuarkusVersion(),
        BazelApplicationModel.Mode.DEV,
        nodes.get(0).id(),
        nodes,
        List.of(),
        new BazelApplicationModel.Platform(List.of(), Map.of(), List.of()));
  }

  @Test
  void modules_areTheApplicationAndItsReloadableWorkspaceJars() throws Exception {
    Path app = bazelDirectory("app", "a");
    Path lib = bazelDirectory("lib", "b");
    Path external = bazelDirectory("external", "c");
    Path fixed = bazelDirectory("fixed", "d");

    var modules =
        DevSession.modules(
            model(
                List.of(
                    node("app", "jar", false, "app", List.of(app.toString())),
                    node("lib", "jar", true, "lib", List.of(lib.toString())),
                    node("maven", "jar", false, null, List.of(external.toString())),
                    node("fixed", "jar", false, "fixed", List.of(fixed.toString())))),
            Map.of());

    assertEquals(
        List.of(
            new DevSession.Module(app.toString(), "000-app", app.toRealPath()),
            new DevSession.Module(lib.toString(), "001-lib", lib.toRealPath())),
        modules);
  }

  @Test
  void modules_readEachDirectoryWhereTheInvocationFindsIt() throws Exception {
    Path found = bazelDirectory("found", "a");

    var modules =
        DevSession.modules(
            model(List.of(node("app", "jar", false, "app", List.of("bazel-out/app")))),
            Map.of("bazel-out/app", found));

    assertEquals(found.toRealPath(), modules.get(0).bazelDirectory());
    assertEquals("bazel-out/app", modules.get(0).modelPath());
  }

  @Test
  void modules_failForAModuleOfSeveralPaths() throws Exception {
    Path first = bazelDirectory("first", "a");
    Path second = bazelDirectory("second", "b");
    var model =
        model(
            List.of(
                node("app", "jar", false, "app", List.of(first.toString(), second.toString()))));

    assertThrows(IllegalStateException.class, () -> DevSession.modules(model, Map.of()));
  }

  // ---- continuous tests ----

  /** A TEST model whose application's test sources are built into {@code testOutputs}. */
  private static BazelApplicationModel testModel(
      List<BazelApplicationModel.Node> nodes, List<String> testOutputs) {
    var tests =
        new BazelApplicationModel.SourceSet(
            "tests", List.of(), List.of(), testOutputs, List.of(), List.of());
    var application =
        new BazelApplicationModel.WorkspaceModule(
            "app",
            "//:app",
            ".",
            ".",
            "BUILD.bazel",
            List.of(tests),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            null);
    return new BazelApplicationModel(
        BazelApplicationModel.SCHEMA_VERSION,
        new BazelApplicationModel.Producer("test", "1"),
        com.clementguillot.quarkifier.QuarkifierVersionProvider.targetedQuarkusVersion(),
        BazelApplicationModel.Mode.TEST,
        nodes.get(0).id(),
        nodes,
        List.of(application),
        new BazelApplicationModel.Platform(List.of(), Map.of(), List.of()));
  }

  @Test
  void testModules_areTheTestClassesAndTheWorkspaceJarsOnlyTheTestsReach() throws Exception {
    Path app = bazelDirectory("app", "a");
    Path lib = bazelDirectory("lib", "b");
    Path fixture = bazelDirectory("fixture", "c");
    Path firstTests = bazelDirectory("first-tests", "d");
    Path secondTests = bazelDirectory("second-tests", "e");
    var devModules =
        List.of(
            new DevSession.Module(app.toString(), "000-app", app.toRealPath()),
            new DevSession.Module(lib.toString(), "001-lib", lib.toRealPath()));

    var testModules =
        DevSession.testModules(
            testModel(
                List.of(
                    node("app", "jar", false, "app", List.of(app.toString())),
                    node("lib", "jar", true, "lib", List.of(lib.toString())),
                    node("fixture", "jar", true, "fixture", List.of(fixture.toString()))),
                List.of(firstTests.toString(), secondTests.toString())),
            devModules,
            Map.of());

    assertEquals(
        List.of(
            new DevSession.Module(firstTests.toString(), "test-classes", firstTests.toRealPath()),
            new DevSession.Module(secondTests.toString(), "test-classes", secondTests.toRealPath()),
            new DevSession.Module(fixture.toString(), "002-fixture", fixture.toRealPath())),
        testModules);
  }

  @Test
  void structureIdentity_isTheSameForEveryTestTargetSetOfOneApplication() throws Exception {
    Path app = bazelDirectory("app", "a");
    Path firstTests = bazelDirectory("first-tests", "d");
    Path secondTests = bazelDirectory("second-tests", "e");
    var nodes = List.of(applicationNode(app));
    var severalTestTargets =
        testModel(nodes, List.of(firstTests.toString(), secondTests.toString()));
    var oneTestTarget = testModel(nodes, List.of(secondTests.toString()));

    assertEquals(
        TestRuntimeSession.structureIdentity(
            oneTestTarget, sessionModuleDeclarations(oneTestTarget), "jdk/lib/modules\tjdk/3"),
        TestRuntimeSession.structureIdentity(
            severalTestTargets,
            sessionModuleDeclarations(severalTestTargets),
            "jdk/lib/modules\tjdk/3"));
  }

  @Test
  void structureIdentity_differsForADifferentStagedFile() throws Exception {
    Path app = bazelDirectory("app", "a");
    Path tests = bazelDirectory("tests", "d");
    var model = testModel(List.of(applicationNode(app)), List.of(tests.toString()));

    assertNotEquals(
        TestRuntimeSession.structureIdentity(
            model, sessionModuleDeclarations(model), "_main/web/library.jar\tfirst-library/9"),
        TestRuntimeSession.structureIdentity(
            model, sessionModuleDeclarations(model), "_main/web/library.jar\tsecond-library/9"));
  }

  @Test
  void selectTestClassOutputs_keepsTheTestTargetsHoldingTheSelectedClasses() throws Exception {
    Path app = bazelDirectory("app", "a");
    Path firstTests = bazelDirectory("first-tests", "d");
    Files.writeString(firstTests.resolve("my/FirstTest.class"), "first");
    Path secondTests = bazelDirectory("second-tests", "e");
    Files.writeString(secondTests.resolve("my/SecondTest.class"), "second");
    var suite =
        testModel(
            List.of(applicationNode(app)), List.of(firstTests.toString(), secondTests.toString()));

    var selected = DevSession.selectTestClassOutputs(suite, List.of("my.SecondTest"), Map.of());

    assertEquals(
        List.of(new DevSession.Module(secondTests.toString(), "test-classes", secondTests.toRealPath())),
        DevSession.testModules(selected, DevSession.modules(selected, Map.of()), Map.of()));
    assertEquals(
        TestRuntimeSession.structureIdentity(suite, sessionModuleDeclarations(suite), ""),
        TestRuntimeSession.structureIdentity(selected, sessionModuleDeclarations(selected), ""));
  }

  @Test
  void withTestClassOutputs_narrowsTheTestSourcesToTheSessionPlansTestClasses() throws Exception {
    Path app = bazelDirectory("app", "a");
    var suite =
        testModel(
            List.of(applicationNode(app)), List.of("bazel-out/first-tests", "bazel-out/second-tests"));

    var narrowed = DevSession.withTestClassOutputs(suite, List.of("bazel-out/second-tests"));

    assertEquals(
        List.of(new DevModuleDeclaration("bazel-out/second-tests", DevSession.TEST_CLASSES)),
        DevSession.sessionModuleDeclarations(narrowed, narrowed).stream()
            .filter(module -> DevSession.TEST_CLASSES.equals(module.name()))
            .toList());
  }

  @Test
  void selectTestClassOutputs_failsForAClassNoTestTargetHolds() throws Exception {
    Path app = bazelDirectory("app", "a");
    Path tests = bazelDirectory("tests", "d");
    var suite = testModel(List.of(applicationNode(app)), List.of(tests.toString()));

    assertThrows(
        java.io.IOException.class,
        () -> DevSession.selectTestClassOutputs(suite, List.of("my.MissingTest"), Map.of()));
  }

  /** The application node of a TEST model, whose classes are in {@code app}. */
  private static BazelApplicationModel.Node applicationNode(Path app) {
    var workspaceApplication = node("app", "jar", false, "app", List.of(app.toString()));
    return new BazelApplicationModel.Node(
        workspaceApplication.id(),
        BazelApplicationModel.NodeKind.APPLICATION,
        workspaceApplication.coordinates(),
        workspaceApplication.paths(),
        workspaceApplication.dependencies(),
        workspaceApplication.classpath(),
        workspaceApplication.workspaceModuleId(),
        workspaceApplication.bazelLabel());
  }

  /** The modules a test runtime's session holds for {@code testModel}: its own, then its tests'. */
  private static List<DevModuleDeclaration> sessionModuleDeclarations(
      BazelApplicationModel testModel) {
    return DevSession.sessionModuleDeclarations(testModel, testModel);
  }

  @Test
  void start_mergesTheTestClassDirectoriesIntoOne() throws Exception {
    Path first = bazelDirectory("first-tests", "same");
    Path second = bazelDirectory("second-tests", "same");
    Files.writeString(second.resolve("my/SecondTest.class"), "second");

    DevSession session =
        DevSession.start(
            tempDir.resolve("session"),
            List.of(
                new DevSession.Module("bazel-out/first", "test-classes", first),
                new DevSession.Module("bazel-out/second", "test-classes", second)));

    assertEquals(session.root().resolve("current/test-classes"), session.testClasses());
    assertEquals("same", read(session.testClasses().resolve("my/App.class")));
    assertEquals("second", read(session.testClasses().resolve("my/SecondTest.class")));
    assertEquals(session.testClasses(), session.classPaths().get("bazel-out/second"));
    assertTrue(Files.isDirectory(session.testTrigger()));
  }

  @Test
  void start_failsForTwoTestClassDirectoriesHoldingOneFileApart() throws Exception {
    Path first = bazelDirectory("first-tests", "one");
    Path second = bazelDirectory("second-tests", "other");

    var exception =
        assertThrows(
            java.io.IOException.class,
            () ->
                DevSession.start(
                    tempDir.resolve("session"),
                    List.of(
                        new DevSession.Module("bazel-out/first", "test-classes", first),
                        new DevSession.Module("bazel-out/second", "test-classes", second))));

    assertTrue(exception.getMessage().contains("my/App.class"), exception.getMessage());
  }
}
