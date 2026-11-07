package com.clementguillot.quarkifier.watcher;

import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Mirrors built outputs into the project directories the dev application reads them from.
 *
 * <p>Some extensions reload a file of the project directory in place but restart the application
 * for the same file on the classpath. The Web Bundler is the case this exists for: it symlinks the
 * local web directory's assets into its staging directory and watches them itself, re-bundling on a
 * modification without restarting Quarkus, while any change to a {@code web/} asset on the
 * classpath restarts the application. A module the build rewrites on every frontend edit therefore
 * has to reach the running application as a project file.
 *
 * <p>Each destination directory belongs to the dev session. After a mirror it holds exactly the
 * files of its outputs — a directory output contributes its entries at their relative paths, a file
 * output contributes itself under its own name — and anything else in it is deleted. That is what
 * makes a restarted session correct: files an earlier session left behind for an output that no
 * longer produces them are gone after the first mirror.
 *
 * <p>How a file is written decides what the dev application sees, because its watcher tells a
 * modification from an addition. Quarkus reports a rename onto an existing file as an addition, and
 * the Web Bundler restarts the application on any addition or removal, so a changed file is
 * rewritten in place, through its existing inode, which a watcher reports as a modification.
 *
 * <p>The rewrite is one write call carrying the whole new content, not truncation followed by a
 * stream of writes. Every write call is a modification event of its own, and the Web Bundler queues
 * a complete bundling for each modification it is told of: a linked module of tens of megabytes
 * written in the usual 8 KiB chunks is bundled once per batch of events the watcher happens to
 * drain, the early bundlings reading a partly written file. Written in one call, the file changes
 * from its old content to its new in a single modification. When the new content is shorter, the
 * file is cut to its length after the write, never emptied before it.
 *
 * <p>Files whose content is unchanged are not touched at all, and an output file whose modification
 * time and size are the same as at the previous mirror is not even read.
 */
public final class ProjectFileMirror {

  /** Destination directory to the outputs mirrored into it, in declaration order. */
  private final Map<Path, List<Path>> outputsByDirectory;

  /** Output file to its modification time and size when it was last mirrored. */
  private final Map<Path, Stamp> mirrored = new ConcurrentHashMap<>();

  private record Stamp(FileTime modified, long size) {}

  /**
   * Creates a mirror of the given outputs.
   *
   * @param directoriesByOutput each output (a file or a directory) to the directory it is mirrored
   *     into
   */
  public ProjectFileMirror(Map<Path, Path> directoriesByOutput) {
    Map<Path, List<Path>> grouped = new LinkedHashMap<>();
    directoriesByOutput.forEach(
        (output, directory) ->
            grouped
                .computeIfAbsent(directory.toAbsolutePath().normalize(), d -> new ArrayList<>())
                .add(output));
    this.outputsByDirectory = grouped;
  }

  /** Reports whether there is anything to mirror. */
  public boolean isEmpty() {
    return outputsByDirectory.isEmpty();
  }

  /**
   * Reports whether {@code path} lies in a destination directory, where every change is the
   * mirror's own writing rather than an edit a rebuild should follow.
   */
  public boolean owns(Path path) {
    Path absolute = path.toAbsolutePath().normalize();
    return outputsByDirectory.keySet().stream().anyMatch(absolute::startsWith);
  }

  /**
   * Brings every destination directory in line with its outputs.
   *
   * <p>Changed files are written before new ones are created and extraneous ones deleted, so a
   * watcher that batches its events sees an edit that only modified modules as modifications alone.
   *
   * @return the number of files written or deleted
   * @throws IOException if an output cannot be read or a destination cannot be written
   */
  public int mirror() throws IOException {
    int changes = 0;
    for (Map.Entry<Path, List<Path>> entry : outputsByDirectory.entrySet()) {
      changes += mirrorInto(entry.getKey(), entry.getValue());
    }
    return changes;
  }

  private int mirrorInto(Path directory, List<Path> outputs) throws IOException {
    Map<Path, Path> collected = new TreeMap<>();
    for (Path output : outputs) {
      collectFiles(output, collected);
    }
    // The virtual threads read the wanted files from an immutable copy.
    Map<Path, Path> wanted = Map.copyOf(collected);
    Files.createDirectories(directory);

    // Each phase runs every file's operation on a virtual thread of its own, and finishes before
    // the next begins.
    List<Path> existing = new ArrayList<>();
    List<Path> created = new ArrayList<>();
    VirtualThreadFileOperations.scatterAndGatherEachFile(
        List.copyOf(collected.keySet()),
        relative -> Files.exists(directory.resolve(relative)),
        (relative, exists) -> (exists ? existing : created).add(relative));
    int[] changes = {0};
    VirtualThreadFileOperations.scatterAndGatherEachFile(
        existing,
        relative -> writeIfChanged(wanted.get(relative), directory.resolve(relative)),
        (relative, written) -> changes[0] += written ? 1 : 0);
    VirtualThreadFileOperations.applyToEachFile(
        created, relative -> writeIfChanged(wanted.get(relative), directory.resolve(relative)));
    return changes[0] + created.size() + deleteExtraneous(directory, wanted);
  }

  /** Adds the regular files of {@code output} to {@code wanted}, keyed by destination path. */
  private static void collectFiles(Path output, Map<Path, Path> wanted) throws IOException {
    if (!Files.exists(output)) {
      throw new IOException("Output to mirror does not exist: " + output);
    }
    if (!Files.isDirectory(output)) {
      wanted.put(output.getFileName(), output);
      return;
    }
    for (Path file : VirtualThreadFileOperations.listTree(output, false).files()) {
      wanted.put(output.relativize(file), file);
    }
  }

  /**
   * Rewrites {@code target} in place with the content of {@code source} unless it already holds it.
   *
   * @return whether {@code target} was written
   */
  private boolean writeIfChanged(Path source, Path target) throws IOException {
    BasicFileAttributes attributes = Files.readAttributes(source, BasicFileAttributes.class);
    Stamp stamp = new Stamp(attributes.lastModifiedTime(), attributes.size());
    if (stamp.equals(mirrored.get(source)) && Files.exists(target)) {
      return false;
    }
    byte[] content = Files.readAllBytes(source);
    boolean write =
        !Files.exists(target)
            || Files.size(target) != content.length
            || !Arrays.equals(Files.readAllBytes(target), content);
    if (write) {
      Files.createDirectories(target.getParent());
      rewriteInPlace(target, content);
    }
    mirrored.put(source, stamp);
    return write;
  }

  /**
   * Replaces the content of {@code target} with {@code content} in one write call through its
   * existing inode, creating it if absent, then cuts it to that length if it was longer.
   */
  private static void rewriteInPlace(Path target, byte[] content) throws IOException {
    // A direct buffer is handed to the kernel as it is; a heap buffer would first be copied into
    // a temporary native one.
    ByteBuffer buffer = ByteBuffer.allocateDirect(content.length).put(content).flip();
    try (FileChannel channel =
        FileChannel.open(target, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
      while (buffer.hasRemaining()) {
        channel.write(buffer, buffer.position());
      }
      if (channel.size() > content.length) {
        channel.truncate(content.length);
      }
    }
  }

  /** Deletes what {@code directory} holds beyond {@code wanted}, then its emptied directories. */
  private static int deleteExtraneous(Path directory, Map<Path, Path> wanted)
      throws IOException {
    VirtualThreadFileOperations.TreeListing tree =
        VirtualThreadFileOperations.listTree(directory, false);
    List<Path> extraneousFiles =
        tree.files().stream().filter(file -> !wanted.containsKey(directory.relativize(file))).toList();
    // A directory is emptied when no kept file is below it.
    Set<Path> holdingKeptFiles = new HashSet<>();
    for (Path file : tree.files()) {
      if (wanted.containsKey(directory.relativize(file))) {
        // A directory recorded before has its own parents recorded with it.
        Path parent = file.getParent();
        while (parent != null && !parent.equals(directory) && holdingKeptFiles.add(parent)) {
          parent = parent.getParent();
        }
      }
    }
    Set<Path> emptiedDirectories =
        tree.directories().stream()
            .filter(dir -> !dir.equals(directory) && !holdingKeptFiles.contains(dir))
            .collect(Collectors.toUnmodifiableSet());
    // The emptied trees and the extraneous files outside them are deleted together, every entry
    // on a virtual thread of its own.
    List<Path> deletedRoots =
        Stream.concat(
                extraneousFiles.stream()
                    .filter(file -> !emptiedDirectories.contains(file.getParent())),
                emptiedDirectories.stream()
                    .filter(dir -> !emptiedDirectories.contains(dir.getParent())))
            .toList();
    VirtualThreadFileOperations.deleteTrees(deletedRoots);
    return extraneousFiles.size();
  }
}
