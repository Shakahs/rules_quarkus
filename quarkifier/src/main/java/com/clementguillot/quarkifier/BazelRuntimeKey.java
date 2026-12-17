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
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.HexFormat;

/** Combines Bazel-provided digests without opening or hashing runtime files. */
public final class BazelRuntimeKey {
  private BazelRuntimeKey() {}

  private static final String RUNTIME_KEY_VERSION = "bazel-test-mode-runtime-v2";

  /**
   * The key of a resident runtime: the digests of {@code requiredPaths}' files, which are what its
   * JVM keeps: its configuration (JDK and flags), its JDK, its worker and its system class path.
   *
   * @param inputs the worker request's input digests
   * @param requiredPaths each file's key path to {@code F:} or {@code D:} and its exec path
   * @throws IOException if a required file has no BuildBuddy FileNode digest
   */
  public static String calculateRuntimeKey(List<Input> inputs, Map<String, String> requiredPaths)
      throws IOException {
    return hash(RUNTIME_KEY_VERSION, requiredDigests(inputs, requiredPaths));
  }

  /**
   * The key entries of {@code requiredPaths}' files, sorted: {@code <key path>\t<base64 FileNode>}
   * lines, from which {@link #configuredRuntimeKey} computes the key once the test's
   * configuration is added. Model assembly writes the entries a suite's tests share, its JDK,
   * worker and system class path, so the key is the same as {@link #calculateRuntimeKey} over all
   * of them: it names what the runtime's JVM keeps, never the suite.
   *
   * @param inputs the worker request's input digests
   * @param requiredPaths each file's key path to {@code F:} or {@code D:} and its exec path
   * @throws IOException if a required file has no BuildBuddy FileNode digest
   */
  public static List<String> runtimeKeyEntries(List<Input> inputs, Map<String, String> requiredPaths)
      throws IOException {
    var encoder = Base64.getEncoder();
    return requiredDigests(inputs, requiredPaths).entrySet().stream()
        .map(entry -> entry.getKey() + "\t" + encoder.encodeToString(entry.getValue()))
        .toList();
  }

  /**
   * The runtime key of a test: {@link #calculateRuntimeKey} over the entries {@link
   * #runtimeKeyEntries} wrote and the test's runtime configuration under {@code @configuration}.
   *
   * @param entries the {@link #runtimeKeyEntries} lines
   * @param inputs the worker request's input digests
   * @param configurationPath the exec path of the test's runtime configuration
   * @throws IOException if an entry is malformed, or the configuration has no BuildBuddy FileNode
   *     digest
   */
  public static String configuredRuntimeKey(
      List<String> entries, List<Input> inputs, String configurationPath) throws IOException {
    var digests = requiredDigests(inputs, Map.of("@configuration", "F:" + configurationPath));
    var decoder = Base64.getDecoder();
    for (String entry : entries) {
      int separator = entry.indexOf('\t');
      if (separator <= 0) {
        throw new IOException("Invalid runtime key entry: " + entry);
      }
      if (digests.put(entry.substring(0, separator), decoder.decode(entry.substring(separator + 1)))
          != null) {
        throw new IOException("Duplicate runtime key entry: " + entry.substring(0, separator));
      }
    }
    return hash(RUNTIME_KEY_VERSION, digests);
  }

  private static TreeMap<String, byte[]> requiredDigests(
      List<Input> inputs, Map<String, String> requiredPaths) throws IOException {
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
    return digests;
  }

  private static String hash(String version, TreeMap<String, byte[]> digests) throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("JDK must support SHA-256", failure);
    }
    try (var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
      writeBytes(output, version.getBytes(StandardCharsets.UTF_8));
      output.writeInt(digests.size());
      for (var entry : digests.entrySet()) {
        writeBytes(output, entry.getKey().getBytes(StandardCharsets.UTF_8));
        writeBytes(output, entry.getValue());
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  /**
   * The content digest of every file under {@code modulePaths}, as the worker request's input
   * digests give it, sorted: {@code <module path>/<path in the module>\t<hash>/<size>} lines, which
   * the test-mode runtime's session compares across generations instead of the files' contents.
   *
   * @param inputs the worker request's input digests
   * @param modulePaths the dev modules' directories, as exec paths
   * @throws IOException if an input under a module has no BuildBuddy FileNode digest
   */
  public static List<String> moduleFileDigests(List<Input> inputs, List<String> modulePaths)
      throws IOException {
    var modules = new HashSet<>(modulePaths);
    var digests = new TreeMap<String, String>();
    for (Input input : inputs) {
      if (isUnderModule(input.getPath(), modules)) {
        digests.put(input.getPath(), fileDigest(input));
      }
    }
    return digests.entrySet().stream()
        .map(entry -> entry.getKey() + "\t" + entry.getValue())
        .toList();
  }

  /**
   * The paths of {@code files} under {@code modulePaths}, sorted: {@code <module path>/<path in
   * the module>} lines.
   *
   * @param files file paths, such as those {@link #moduleFileDigests} lists
   * @param modulePaths the modules' directories, as exec paths
   */
  public static List<String> moduleFiles(Collection<String> files, List<String> modulePaths) {
    var modules = new HashSet<>(modulePaths);
    return files.stream()
        .filter(path -> isUnderModule(path, modules))
        .sorted()
        .distinct()
        .toList();
  }

  /**
   * The runfiles path and content digest of every file the runtime reads from its runfiles, as the
   * worker request's input digests give them, sorted: {@code <runfiles path>\t<hash>/<size>}
   * lines. Each action synchronizes the runtime's staged runfiles to exactly these files, copying
   * those whose digest changed. A directory input contributes each file Bazel lists below it.
   *
   * @param inputs the worker request's input digests
   * @param requiredPaths each staged input's runfiles short path to {@code F:} or {@code D:} and
   *     its exec path
   * @param workspaceName the main repository's runfiles directory name
   * @throws IOException if a covered input has no BuildBuddy FileNode digest
   */
  public static List<String> stagedFileDigests(
      List<Input> inputs, Map<String, String> requiredPaths, String workspaceName)
      throws IOException {
    var inputsByPath = new TreeMap<String, Input>();
    for (Input input : inputs) {
      inputsByPath.put(input.getPath(), input);
    }
    var digests = new TreeMap<String, String>();
    for (Map.Entry<String, String> required : requiredPaths.entrySet()) {
      String runfilesPath = runfilesPath(required.getKey(), workspaceName);
      String execPath = required.getValue().substring(2);
      if (required.getValue().startsWith("D:")) {
        // '0' follows '/': the sub-map holds exactly the paths below the directory.
        for (Map.Entry<String, Input> file :
            inputsByPath.subMap(execPath + "/", execPath + "0").entrySet()) {
          digests.put(
              runfilesPath + file.getKey().substring(execPath.length()),
              fileDigest(file.getValue()));
        }
      } else {
        Input input = inputsByPath.get(execPath);
        if (input == null) {
          throw new IOException("Bazel supplied no input digest for " + execPath);
        }
        digests.put(runfilesPath, fileDigest(input));
      }
    }
    return digests.entrySet().stream()
        .map(entry -> entry.getKey() + "\t" + entry.getValue())
        .toList();
  }

  /**
   * The path, below a runfiles directory, of the file at runfiles short path {@code shortPath}:
   * another repository's file is in that repository's directory, the main repository's in {@code
   * workspaceName}.
   */
  public static String runfilesPath(String shortPath, String workspaceName) {
    return shortPath.startsWith("../") ? shortPath.substring(3) : workspaceName + "/" + shortPath;
  }

  /** The {@code <hash>/<size>} content digest of {@code input}'s BuildBuddy FileNode metadata. */
  private static String fileDigest(Input input) throws IOException {
    FileNode metadata = FileNode.parseFrom(input.getDigest());
    if (!metadata.hasDigest() || metadata.getDigest().getHash().isEmpty()) {
      throw new IOException(
          "Runtime reuse requires BuildBuddy FileNode input metadata for " + input.getPath());
    }
    return metadata.getDigest().getHash() + "/" + metadata.getDigest().getSizeBytes();
  }

  /** Whether {@code path} is a file below one of {@code modules}' directories. */
  private static boolean isUnderModule(String path, Set<String> modules) {
    for (int separator = path.lastIndexOf('/');
        separator > 0;
        separator = path.lastIndexOf('/', separator - 1)) {
      if (modules.contains(path.substring(0, separator))) {
        return true;
      }
    }
    return false;
  }

  private static void writeBytes(DataOutputStream output, byte[] bytes) throws IOException {
    output.writeInt(bytes.length);
    output.write(bytes);
  }
}
