package com.clementguillot.quarkifier.file;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.StructuredTaskScope.Subtask;

/**
 * Runs every file operation as a subtask of a {@link StructuredTaskScope}, on a virtual thread of
 * its own, at most {@value #CONCURRENT_FILE_OPERATIONS} file system calls at a time across the
 * JVM. ({@code StructuredTaskScope} is a preview API in Java 27: the Quarkifier and every JVM that
 * runs it enable preview features.)
 *
 * <p>A package or module holds hundreds to thousands of files, each copied, linked or read on its
 * own. A virtual thread blocked on file I/O lets the JDK run another, so the operations are not
 * limited to one per CPU; the JVM-wide permits keep the file system from being handed thousands of
 * requests at once. A permit is held for one file's operation alone, never while a thread joins
 * its subtasks.
 *
 * <p>A tree is walked one entry per subtask: a directory's subtask forks one subtask for each of its
 * entries in a scope of its own as soon as it has listed them, and joins them. A failed subtask
 * cancels its scope, and the failure is rethrown as the operation threw it.
 *
 * <p>The files handed in are copied into immutable lists before any subtask is forked, and what
 * the subtasks find is collected in concurrent collections. An operation must likewise only read
 * immutable or concurrent collections, and write concurrent ones.
 */
public final class VirtualThreadFileOperations {

  /** How many file system operations run at once in this JVM. */
  public static final int CONCURRENT_FILE_OPERATIONS = 32;

  private static final Semaphore FILE_OPERATION_PERMITS = new Semaphore(CONCURRENT_FILE_OPERATIONS);

  /** An operation on one file. */
  @FunctionalInterface
  public interface FileOperation<T> {
    void apply(T file) throws IOException;
  }

  /** The concurrent half of a scatter/gather: prepares one file's result. */
  @FunctionalInterface
  public interface FileScatter<T, R> {
    R scatter(T file) throws IOException;
  }

  /** The sequential half of a scatter/gather: takes one file's prepared result. */
  @FunctionalInterface
  public interface FileGather<T, R> {
    void gather(T file, R scattered) throws IOException;
  }

  /** One file system call, run under a permit. */
  @FunctionalInterface
  private interface FileSystemCall<R> {
    R call() throws IOException;
  }

  private VirtualThreadFileOperations() {}

  /**
   * Applies {@code operation} to each of {@code files}, each in a subtask of its own, and returns
   * once every one has finished. The operation holds a permit while it runs, so it must be one
   * file's operation and start none of this class's.
   *
   * @throws IOException the first failure
   */
  public static <T> void applyToEachFile(Collection<T> files, FileOperation<T> operation)
      throws IOException {
    List<T> immutableFiles = List.copyOf(files);
    try (var scope = StructuredTaskScope.<Void>open()) {
      for (T file : immutableFiles) {
        scope.fork(
            () ->
                callWithFilePermit(
                    () -> {
                      operation.apply(file);
                      return null;
                    }));
      }
      joinFileOperations(scope);
    }
  }

  /**
   * Scatters each of {@code files} in a subtask of its own, then gathers each one's result on the
   * calling thread, in the order of {@code files}. A scatter holds a permit while it runs, so it
   * must be one file's operation and start none of this class's.
   *
   * @throws IOException the first failure; every scatter has then finished, so the caller may
   *     remove what they wrote
   */
  public static <T, R> void scatterAndGatherEachFile(
      List<T> files, FileScatter<T, R> scatter, FileGather<T, R> gather) throws IOException {
    List<T> immutableFiles = List.copyOf(files);
    try (var scope = StructuredTaskScope.<R>open()) {
      List<Subtask<R>> scatteredFiles = new ArrayList<>(immutableFiles.size());
      for (T file : immutableFiles) {
        scatteredFiles.add(scope.fork(() -> callWithFilePermit(() -> scatter.scatter(file))));
      }
      joinFileOperations(scope);
      for (int index = 0; index < immutableFiles.size(); index++) {
        gather.gather(immutableFiles.get(index), scatteredFiles.get(index).get());
      }
    }
  }

  /**
   * What {@link #listTree} found below a directory, in no particular order.
   *
   * @param directories the directories, the listed one among them
   * @param files every other entry
   */
  public record TreeListing(List<Path> directories, List<Path> files) {}

  /** What one tree's listing has found so far, and the directories it listed through links. */
  private record TreeCollector(
      Queue<Path> directories, Queue<Path> files, Set<Object> linkedDirectories) {

    TreeCollector() {
      this(new ConcurrentLinkedQueue<>(), new ConcurrentLinkedQueue<>(), ConcurrentHashMap.newKeySet());
    }

    TreeListing listing() {
      return new TreeListing(List.copyOf(directories), List.copyOf(files));
    }
  }

  /** Lists one tree ({@link #listTrees}). */
  public static TreeListing listTree(Path root, boolean followLinks) throws IOException {
    return listTrees(List.of(root), followLinks).getFirst();
  }

  /**
   * Lists each directory of {@code roots} and everything under it. Every entry is examined in a
   * subtask of its own, and a directory's entries as soon as it is listed.
   *
   * @param followLinks whether a symbolic link is listed as what it links to, so that a linked
   *     directory is listed through, or as itself, a file
   * @return each root's listing, in the order of {@code roots}
   * @throws FileSystemLoopException if links followed lead back to a directory already listed in
   *     the same tree
   */
  public static List<TreeListing> listTrees(List<Path> roots, boolean followLinks)
      throws IOException {
    LinkOption[] linkOptions =
        followLinks ? new LinkOption[0] : new LinkOption[] {LinkOption.NOFOLLOW_LINKS};
    List<Path> immutableRoots = List.copyOf(roots);
    List<TreeCollector> trees = new ArrayList<>(immutableRoots.size());
    try (var scope = StructuredTaskScope.<Void>open()) {
      for (Path root : immutableRoots) {
        TreeCollector tree = new TreeCollector();
        trees.add(tree);
        scope.fork(
            () -> {
              BasicFileAttributes attributes =
                  callWithFilePermit(
                      () -> Files.readAttributes(root, BasicFileAttributes.class, linkOptions));
              listDirectory(tree, root, attributes, followLinks, linkOptions);
              return null;
            });
      }
      joinFileOperations(scope);
    }
    return trees.stream().map(TreeCollector::listing).toList();
  }

  /** Records {@code directory} in {@code tree}, then examines each of its entries. */
  private static void listDirectory(
      TreeCollector tree,
      Path directory,
      BasicFileAttributes attributes,
      boolean followLinks,
      LinkOption[] linkOptions)
      throws IOException {
    if (followLinks
        && attributes.fileKey() != null
        && !tree.linkedDirectories().add(attributes.fileKey())) {
      throw new FileSystemLoopException(directory.toString());
    }
    tree.directories().add(directory);
    List<Path> entries = callWithFilePermit(() -> readDirectoryEntries(directory));
    try (var scope = StructuredTaskScope.<Void>open()) {
      for (Path entry : entries) {
        scope.fork(
            () -> {
              BasicFileAttributes entryAttributes =
                  callWithFilePermit(
                      () -> Files.readAttributes(entry, BasicFileAttributes.class, linkOptions));
              if (entryAttributes.isDirectory()) {
                listDirectory(tree, entry, entryAttributes, followLinks, linkOptions);
              } else {
                tree.files().add(entry);
              }
              return null;
            });
      }
      joinFileOperations(scope);
    }
  }

  /** Deletes one tree ({@link #deleteTrees}). */
  public static void deleteTree(Path root) throws IOException {
    deleteTrees(List.of(root));
  }

  /**
   * Deletes each of {@code roots} and everything under it, without following links. Every entry is
   * deleted in a subtask of its own, a directory's entries as soon as it is listed, and the
   * directory itself once they are gone. A root that is no directory is deleted as a file, and one
   * that does not exist is skipped.
   */
  public static void deleteTrees(Collection<Path> roots) throws IOException {
    List<Path> immutableRoots = List.copyOf(roots);
    try (var scope = StructuredTaskScope.<Void>open()) {
      for (Path root : immutableRoots) {
        scope.fork(
            () -> {
              deleteEntry(root);
              return null;
            });
      }
      joinFileOperations(scope);
    }
  }

  /** Deletes {@code entry}, and first everything in it when it is a directory. */
  private static void deleteEntry(Path entry) throws IOException {
    if (!callWithFilePermit(() -> Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS))) {
      callWithFilePermit(() -> Files.deleteIfExists(entry));
      return;
    }
    List<Path> children = callWithFilePermit(() -> readDirectoryEntries(entry));
    try (var scope = StructuredTaskScope.<Void>open()) {
      for (Path child : children) {
        scope.fork(
            () -> {
              deleteEntry(child);
              return null;
            });
      }
      joinFileOperations(scope);
    }
    callWithFilePermit(
        () -> {
          Files.delete(entry);
          return null;
        });
  }

  private static List<Path> readDirectoryEntries(Path directory) throws IOException {
    List<Path> entries = new ArrayList<>();
    try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory)) {
      stream.forEach(entries::add);
    }
    return List.copyOf(entries);
  }

  /** Runs {@code call} once one of the JVM's {@value #CONCURRENT_FILE_OPERATIONS} permits is free. */
  private static <R> R callWithFilePermit(FileSystemCall<R> call) throws IOException {
    try {
      FILE_OPERATION_PERMITS.acquire();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted while waiting to start a file operation");
    }
    try {
      return call.call();
    } finally {
      FILE_OPERATION_PERMITS.release();
    }
  }

  /**
   * Joins {@code scope}'s subtasks, rethrowing the first one's failure as the operation threw it,
   * so a caller sees what a sequential loop would have thrown.
   */
  public static void joinFileOperations(StructuredTaskScope<?, ?, ExecutionException> scope)
      throws IOException {
    try {
      scope.join();
    } catch (ExecutionException failed) {
      switch (failed.getCause()) {
        case IOException failure -> throw failure;
        case RuntimeException failure -> throw failure;
        case Error failure -> throw failure;
        default -> throw new IOException("A file operation failed", failed.getCause());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted while waiting for file operations");
    }
  }
}
