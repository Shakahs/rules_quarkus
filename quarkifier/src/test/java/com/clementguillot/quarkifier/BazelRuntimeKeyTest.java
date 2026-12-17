package com.clementguillot.quarkifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.devtools.build.lib.worker.WorkerProtocol.Input;
import build.bazel.remote.execution.v2.Digest;
import build.bazel.remote.execution.v2.FileNode;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BazelRuntimeKeyTest {
  private static Input input(String path, String digest) {
    return Input.newBuilder().setPath(path).setDigest(FileNode.newBuilder()
        .setName(path.substring(path.lastIndexOf('/') + 1))
        .setDigest(Digest.newBuilder().setHash(digest).setSizeBytes(42))
        .build().toByteString()).build();
  }

  @Test
  void ignoreIncidentalNamesButPreserveExecutableMetadata() throws IOException {
    var first = input("first.json", "same-content");
    var second = input("second.json", "same-content");
    String original = BazelRuntimeKey.calculateRuntimeKey(
        List.of(first), Map.of("@configuration", "F:first.json"));
    assertEquals(original, BazelRuntimeKey.calculateRuntimeKey(
        List.of(second), Map.of("@configuration", "F:second.json")));
    var executable = second.toBuilder().setDigest(FileNode.parseFrom(second.getDigest())
        .toBuilder().setIsExecutable(true).build().toByteString()).build();
    assertNotEquals(original, BazelRuntimeKey.calculateRuntimeKey(
        List.of(executable), Map.of("@configuration", "F:second.json")));
  }

  @Test
  void useSuppliedDigestsWithoutReadingFiles() throws IOException {
    var required = Map.of("application", "F:absent/app.jar", "jdk", "D:absent/jdk");
    var app = input("absent/app.jar", "application-digest");
    var jdk = input("absent/jdk/lib/modules", "jdk-digest");
    String original = BazelRuntimeKey.calculateRuntimeKey(List.of(app, jdk), required);
    assertEquals(original, BazelRuntimeKey.calculateRuntimeKey(
        List.of(jdk, input("unselected.jar", "irrelevant"), app), required));
    assertNotEquals(original, BazelRuntimeKey.calculateRuntimeKey(
        List.of(app, input("absent/jdk/lib/modules", "changed-jdk")), required));
    assertNotEquals(original, BazelRuntimeKey.calculateRuntimeKey(
        List.of(input("absent/app.jar", "changed-app"), jdk), required));
    assertNotEquals(original, BazelRuntimeKey.calculateRuntimeKey(List.of(app), required));
    assertThrows(IOException.class, () -> BazelRuntimeKey.calculateRuntimeKey(List.of(jdk), required));
    assertThrows(IOException.class, () -> BazelRuntimeKey.calculateRuntimeKey(List.of(), required));
  }

  @Test
  void listTheDigestOfEveryFileBelowADevModuleAndNoOther() throws IOException {
    var digests = BazelRuntimeKey.moduleFileDigests(
        List.of(
            input("bazel-out/bin/app.quarkus-classes/my/App.class", "app-digest"),
            input("bazel-out/bin/app.quarkus-classes-other/my/Other.class", "other-digest"),
            input("bazel-out/bin/lib.quarkus-classes/META-INF/beans.xml", "beans-digest"),
            input("external/maven/library.jar", "library-digest")),
        List.of("bazel-out/bin/app.quarkus-classes", "bazel-out/bin/lib.quarkus-classes"));
    assertEquals(
        List.of(
            "bazel-out/bin/app.quarkus-classes/my/App.class\tapp-digest/42",
            "bazel-out/bin/lib.quarkus-classes/META-INF/beans.xml\tbeans-digest/42"),
        digests);
  }

  @Test
  void keyATestsRuntimeAsOneKeyOverItsConfigurationAndSharedEntries() throws IOException {
    var shared = Map.of("application", "F:absent/app.jar", "jdk", "D:absent/jdk");
    var app = input("absent/app.jar", "application-digest");
    var jdk = input("absent/jdk/lib/modules", "jdk-digest");
    var configuration = input("bazel-out/bin/web/Test.runtime-configuration.json", "flags");
    List<String> entries = BazelRuntimeKey.runtimeKeyEntries(List.of(app, jdk), shared);
    String key = BazelRuntimeKey.configuredRuntimeKey(
        entries, List.of(configuration), "bazel-out/bin/web/Test.runtime-configuration.json");
    assertEquals(
        BazelRuntimeKey.calculateRuntimeKey(
            List.of(app, jdk, configuration),
            Map.of(
                "application", "F:absent/app.jar",
                "jdk", "D:absent/jdk",
                "@configuration", "F:bazel-out/bin/web/Test.runtime-configuration.json")),
        key);
    assertEquals(key, BazelRuntimeKey.configuredRuntimeKey(
        entries,
        List.of(input("bazel-out/bin/web/Other.runtime-configuration.json", "flags")),
        "bazel-out/bin/web/Other.runtime-configuration.json"));
    assertNotEquals(key, BazelRuntimeKey.configuredRuntimeKey(
        entries,
        List.of(input("bazel-out/bin/web/Test.runtime-configuration.json", "other-flags")),
        "bazel-out/bin/web/Test.runtime-configuration.json"));
    assertThrows(IOException.class, () -> BazelRuntimeKey.configuredRuntimeKey(
        entries, List.of(configuration), "bazel-out/bin/web/Absent.runtime-configuration.json"));
  }

  @Test
  void listThePathOfEveryFileBelowAModuleAndNoOther() {
    var files = BazelRuntimeKey.moduleFiles(
        List.of(
            "bazel-out/bin/web.quarkus-classes/META-INF/resources/_static/app-B.js",
            "bazel-out/bin/web.quarkus-classes-other/my/Other.class",
            "bazel-out/bin/web.quarkus-classes/META-INF/resources/_static/app-A.js",
            "external/maven/library.jar"),
        List.of("bazel-out/bin/web.quarkus-classes"));
    assertEquals(
        List.of(
            "bazel-out/bin/web.quarkus-classes/META-INF/resources/_static/app-A.js",
            "bazel-out/bin/web.quarkus-classes/META-INF/resources/_static/app-B.js"),
        files);
  }

  @Test
  void listTheRunfilesPathAndDigestOfEveryStagedFile() throws IOException {
    var digests = BazelRuntimeKey.stagedFileDigests(
        List.of(
            input("external/jdk/bin/java", "java-digest"),
            input("external/jdk/lib/modules", "modules-digest"),
            input("external/jdk-other/lib/modules", "other-jdk-digest"),
            input("bazel-out/bin/web/data.json", "data-digest"),
            input("bazel-out/bin/web/unstaged.json", "unstaged-digest")),
        Map.of(
            "../jdk", "D:external/jdk",
            "web/data.json", "F:bazel-out/bin/web/data.json"),
        "_main");
    assertEquals(
        List.of(
            "_main/web/data.json\tdata-digest/42",
            "jdk/bin/java\tjava-digest/42",
            "jdk/lib/modules\tmodules-digest/42"),
        digests);
    assertThrows(
        IOException.class,
        () -> BazelRuntimeKey.stagedFileDigests(
            List.of(), Map.of("web/data.json", "F:bazel-out/bin/web/data.json"), "_main"));
  }
}
