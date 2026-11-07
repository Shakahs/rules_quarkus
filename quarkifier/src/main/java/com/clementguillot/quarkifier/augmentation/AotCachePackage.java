package com.clementguillot.quarkifier.augmentation;

import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/** Preserves the JAR modification times HotSpot records in a build-phase AOT cache. */
public final class AotCachePackage {
  static final String FILE_NAME = "app.aot.jar-timestamps";

  private AotCachePackage() {}

  static void recordJarTimestamps(Path packageDirectory) throws IOException {
    if (!Files.isRegularFile(packageDirectory.resolve("app.aot"))) {
      return;
    }
    // Remote artifact transport preserves bytes, not filesystem timestamps. Record these
    // before publishing copies of the trained package. NUL delimiters preserve path names.
    List<Path> jars =
        VirtualThreadFileOperations.listTree(packageDirectory, true).files().stream()
            .filter(path -> path.toString().endsWith(".jar"))
            .sorted()
            .toList();
    Map<Path, Long> jarSeconds = new ConcurrentHashMap<>();
    VirtualThreadFileOperations.applyToEachFile(
        jars,
        jar -> jarSeconds.put(jar, Files.getLastModifiedTime(jar).toInstant().getEpochSecond()));
    try (var output = Files.newOutputStream(packageDirectory.resolve(FILE_NAME))) {
      for (Path jar : jars) {
        String record = jarSeconds.get(jar) + " " + packageDirectory.relativize(jar) + "\0";
        output.write(record.getBytes(StandardCharsets.UTF_8));
      }
    }
  }

  /**
   * The modification time, in epoch seconds, the AOT cache of {@code packageDirectory} recorded for
   * each of its JARs, by the JAR's path relative to the package; empty for a package without one.
   */
  static Map<String, Long> readJarTimestamps(Path packageDirectory) throws IOException {
    Path timestampsFile = packageDirectory.resolve(FILE_NAME);
    if (!Files.isRegularFile(timestampsFile)) {
      return Map.of();
    }
    Map<String, Long> timestamps = new LinkedHashMap<>();
    for (String record : Files.readString(timestampsFile, StandardCharsets.UTF_8).split("\0")) {
      if (record.isEmpty()) {
        continue;
      }
      int separator = record.indexOf(' ');
      timestamps.put(record.substring(separator + 1), Long.parseLong(record.substring(0, separator)));
    }
    return Map.copyOf(timestamps);
  }

  /** Stages an isolated, writable package after Bazel artifact transport. */
  static void stage(Path packageDirectory, Path destination) throws IOException {
    if (!Files.isRegularFile(packageDirectory.resolve(FILE_NAME))) {
      throw new IOException("AOT cache package has no " + FILE_NAME + ": " + packageDirectory);
    }
    Map<String, Long> timestamps = readJarTimestamps(packageDirectory);
    // The package is listed, then each directory created and each file copied on a virtual thread
    // of its own, a file's thread creating its directory first, a JAR given its recorded time once
    // copied.
    VirtualThreadFileOperations.TreeListing tree =
        VirtualThreadFileOperations.listTree(packageDirectory, true);
    Set<Path> directories = Set.copyOf(tree.directories());
    VirtualThreadFileOperations.applyToEachFile(
        Stream.concat(tree.directories().stream(), tree.files().stream()).toList(),
        source -> {
          String relative = packageDirectory.relativize(source).toString();
          Path target = destination.resolve(relative);
          if (directories.contains(source)) {
            Files.createDirectories(target);
            return;
          }
          Files.createDirectories(target.getParent());
          Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
          Long seconds = timestamps.get(relative);
          if (seconds != null) {
            Files.setLastModifiedTime(target, FileTime.from(Instant.ofEpochSecond(seconds)));
          }
        });
  }

  public static void main(String[] args) throws IOException {
    if (args.length != 2) {
      throw new IllegalArgumentException("Expected AOT package directory and test project directory");
    }
    stage(Path.of(args[0]), Path.of(args[1]));
  }
}
