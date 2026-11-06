package com.clementguillot.quarkifier;

import build.bazel.remote.execution.v2.FileNode;
import com.google.devtools.build.lib.worker.WorkerProtocol.Input;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.HexFormat;

/** Combines Bazel-provided digests without opening or hashing runtime files. */
public final class BazelRuntimeKey {
  private BazelRuntimeKey() {}

  public static String calculateRuntimeKey(
      List<Input> inputs, Map<String, String> requiredPaths, String assembledModel) throws IOException {
    if (inputs.isEmpty()) {
      throw new IOException("Runtime reuse requires Bazel worker input digests; enable worker execution");
    }
    var digests = new TreeMap<String, byte[]>();
    for (var required : requiredPaths.entrySet()) {
      boolean directory = required.getValue().startsWith("D:");
      String requiredPath = required.getValue().substring(2);
      if (directory) {
        // Worker requests enumerate files in tree artifacts; an empty tree has no entries.
        digests.put(required.getKey() + "/", new byte[0]);
      }
      boolean found = false;
      for (Input input : inputs) {
        String path = input.getPath();
        if (path.equals(requiredPath) || (directory && path.startsWith(requiredPath + "/"))) {
          if (input.getDigest().isEmpty()) {
            throw new IOException("Bazel supplied an empty digest for " + path);
          }
          // BuildBuddy sends REAPI FileNode metadata as the worker input digest.
          // The required-path mapping already identifies this input; its incidental
          // basename must not distinguish otherwise identical runtime configurations.
          FileNode metadata = FileNode.parseFrom(input.getDigest());
          if (!metadata.hasDigest() || metadata.getDigest().getHash().isEmpty()) {
            throw new IOException("Runtime reuse requires BuildBuddy FileNode input metadata for " + path);
          }
          digests.put(required.getKey() + path.substring(requiredPath.length()),
              metadata.toBuilder().clearName().build().toByteArray());
          found = true;
        }
      }
      if (!found && !directory) {
        throw new IOException("Bazel supplied no input digest for " + required.getValue());
      }
    }
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("JDK must support SHA-256", failure);
    }
    try (var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
      writeBytes(output, "bazel-worker-runtime-v1".getBytes(StandardCharsets.UTF_8));
      // This model is produced by the current action, so it has no Bazel output digest yet.
      writeBytes(output, assembledModel.getBytes(StandardCharsets.UTF_8));
      output.writeInt(digests.size());
      for (var entry : digests.entrySet()) {
        writeBytes(output, entry.getKey().getBytes(StandardCharsets.UTF_8));
        writeBytes(output, entry.getValue());
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void writeBytes(DataOutputStream output, byte[] bytes) throws IOException {
    output.writeInt(bytes.length);
    output.write(bytes);
  }
}
