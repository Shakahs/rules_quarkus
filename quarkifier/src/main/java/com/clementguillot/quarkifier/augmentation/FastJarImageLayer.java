package com.clementguillot.quarkifier.augmentation;

import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

/**
 * Writes a JVM package as a container image layer: a tar of the package directory under {@value
 * #IMAGE_DIRECTORY}, where Quarkus's container images keep the application.
 *
 * <p>An AOT cache trained at build time ({@code quarkus.package.jar.aot.phase=build}) records each
 * JAR's modification time, and HotSpot loads the cache only where every JAR still has it. Bazel
 * moves files without their times, so each JAR's entry carries the time {@link AotCachePackage}
 * recorded. Every other entry has time zero. Entries are owned by root, with mode 0755 for
 * directories and executable files and 0644 for other files, in path order, so the same package
 * writes the same tar.
 *
 * <p>A tar is one sequential stream, so the files' payloads are scattered first: each file is read
 * into memory on a virtual thread of its own, at most {@value
 * VirtualThreadFileOperations#CONCURRENT_FILE_OPERATIONS} at once, so the reads keep the disk's
 * queue full without holding a descriptor per file. The tar is then gathered
 * on one thread, each entry's header written and its payload appended as soon as it is read,
 * while the later files are still being read. Each file is read once and written once. A payload
 * stays in memory until the gather writes it, so the heap holds up to the whole package. (Commons
 * Compress has this scatter/gather for ZIP, {@code ParallelScatterZipCreator}, and none for tar;
 * its only backing store, {@code FileBasedScatterGatherBackingStore}, writes each payload to a
 * file and reads it back.)
 */
public final class FastJarImageLayer {
  static final String IMAGE_DIRECTORY = "deployments";

  private static final String AOT_PACKAGE_DIRECTORY = "quarkus-app";

  /** A regular file anyone may read and execute, as {@link TarArchiveEntry#DEFAULT_FILE_MODE}. */
  private static final int EXECUTABLE_FILE_MODE = 0100755;

  private FastJarImageLayer() {}

  static void write(Path packageDirectory, Path layer) throws IOException {
    Map<String, Long> jarTimestamps =
        AotCachePackage.readJarTimestamps(packageDirectory.resolve(AOT_PACKAGE_DIRECTORY));
    VirtualThreadFileOperations.TreeListing tree =
        VirtualThreadFileOperations.listTree(packageDirectory, true);
    Set<Path> directories = Set.copyOf(tree.directories());
    List<Path> entries = new ArrayList<>(directories);
    entries.addAll(tree.files());
    entries.sort(null);
    try (OutputStream output = Files.newOutputStream(layer);
        var tar = new TarArchiveOutputStream(output)) {
      tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
      tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
      VirtualThreadFileOperations.scatterAndGatherEachFile(
          entries,
          path -> directories.contains(path) ? null : Files.readAllBytes(path),
          (path, payload) -> {
            String relative = packageDirectory.relativize(path).toString().replace('\\', '/');
            tar.putArchiveEntry(layerEntry(relative, path, payload, jarTimestamps));
            if (payload != null) {
              tar.write(payload);
            }
            tar.closeArchiveEntry();
          });
      tar.finish();
    }
  }

  /** The tar entry of {@code path}, at {@code relative} under the image directory. */
  private static TarArchiveEntry layerEntry(
      String relative, Path path, byte[] payload, Map<String, Long> jarTimestamps) {
    String name = relative.isEmpty() ? IMAGE_DIRECTORY : IMAGE_DIRECTORY + "/" + relative;
    TarArchiveEntry entry = new TarArchiveEntry(payload == null ? name + "/" : name);
    entry.setIds(0, 0);
    entry.setUserName("root");
    entry.setGroupName("root");
    entry.setModTime(
        FileTime.from(jarTimestamps.getOrDefault(aotPackagePath(relative), 0L), TimeUnit.SECONDS));
    if (payload == null) {
      entry.setMode(TarArchiveEntry.DEFAULT_DIR_MODE);
    } else {
      entry.setMode(
          Files.isExecutable(path) ? EXECUTABLE_FILE_MODE : TarArchiveEntry.DEFAULT_FILE_MODE);
      entry.setSize(payload.length);
    }
    return entry;
  }

  /** {@code relative}'s path inside the AOT package, as its recorded timestamps name it. */
  private static String aotPackagePath(String relative) {
    String prefix = AOT_PACKAGE_DIRECTORY + "/";
    return relative.startsWith(prefix) ? relative.substring(prefix.length()) : "";
  }

  public static void main(String[] args) throws IOException {
    if (args.length != 2) {
      throw new IllegalArgumentException("Expected the JVM package directory and the layer tar");
    }
    write(Path.of(args[0]), Path.of(args[1]));
  }
}
