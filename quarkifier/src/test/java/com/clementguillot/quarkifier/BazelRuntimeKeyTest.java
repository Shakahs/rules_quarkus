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
        List.of(first), Map.of("@configuration", "F:first.json"), "model");
    assertEquals(original, BazelRuntimeKey.calculateRuntimeKey(
        List.of(second), Map.of("@configuration", "F:second.json"), "model"));
    var executable = second.toBuilder().setDigest(FileNode.parseFrom(second.getDigest())
        .toBuilder().setIsExecutable(true).build().toByteString()).build();
    assertNotEquals(original, BazelRuntimeKey.calculateRuntimeKey(
        List.of(executable), Map.of("@configuration", "F:second.json"), "model"));
  }

  @Test
  void useSuppliedDigestsWithoutReadingFiles() throws IOException {
    var required = Map.of("application", "F:absent/app.jar", "jdk", "D:absent/jdk");
    var app = input("absent/app.jar", "application-digest");
    var jdk = input("absent/jdk/lib/modules", "jdk-digest");
    String original = BazelRuntimeKey.calculateRuntimeKey(List.of(app, jdk), required, "model");
    assertEquals(original, BazelRuntimeKey.calculateRuntimeKey(
        List.of(jdk, input("unselected.jar", "irrelevant"), app), required, "model"));
    assertNotEquals(original, BazelRuntimeKey.calculateRuntimeKey(
        List.of(app, input("absent/jdk/lib/modules", "changed-jdk")), required, "model"));
    assertNotEquals(original, BazelRuntimeKey.calculateRuntimeKey(
        List.of(input("absent/app.jar", "changed-app"), jdk), required, "model"));
    assertNotEquals(original, BazelRuntimeKey.calculateRuntimeKey(List.of(app, jdk), required, "changed-model"));
    assertNotEquals(original, BazelRuntimeKey.calculateRuntimeKey(List.of(app), required, "model"));
    assertThrows(IOException.class, () -> BazelRuntimeKey.calculateRuntimeKey(List.of(jdk), required, "model"));
    assertThrows(IOException.class, () -> BazelRuntimeKey.calculateRuntimeKey(List.of(), required, "model"));
  }
}
