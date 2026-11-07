package com.clementguillot.quarkifier.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VirtualThreadFileOperationsTest {

  @TempDir Path temp;

  @Test
  void runAtMostThirtyTwoFileOperationsAtOnce() throws IOException {
    AtomicInteger running = new AtomicInteger();
    AtomicInteger mostRunning = new AtomicInteger();
    // The first operations wait until every permit is taken, so the bound is reached, not guessed.
    CountDownLatch allPermitsTaken =
        new CountDownLatch(VirtualThreadFileOperations.CONCURRENT_FILE_OPERATIONS);
    VirtualThreadFileOperations.applyToEachFile(
        IntStream.range(0, 500).boxed().toList(),
        file -> {
          mostRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
          allPermitsTaken.countDown();
          try {
            allPermitsTaken.await(10, TimeUnit.SECONDS);
            Thread.sleep(1);
          } catch (InterruptedException e) {
            throw new InterruptedIOException();
          } finally {
            running.decrementAndGet();
          }
        });
    assertEquals(VirtualThreadFileOperations.CONCURRENT_FILE_OPERATIONS, mostRunning.get());
  }

  @Test
  void gatherEveryFileInOrderWhileLaterScattersRun() throws IOException {
    List<Integer> files = IntStream.range(0, 300).boxed().toList();
    List<Integer> gathered = new ArrayList<>();
    VirtualThreadFileOperations.scatterAndGatherEachFile(
        files, file -> file * 2, (file, doubled) -> gathered.add(doubled));
    assertEquals(files.stream().map(file -> file * 2).toList(), gathered);
  }

  @Test
  void listAndDeleteATreeDeeperThanThePermitCount() throws IOException {
    // Every directory's thread waits for its entries; holding a permit while waiting would leave
    // none for the directories below the 32nd level.
    Path deepest = temp.resolve("deep");
    for (int depth = 0; depth < 3 * VirtualThreadFileOperations.CONCURRENT_FILE_OPERATIONS; depth++) {
      deepest = deepest.resolve("level-" + depth);
    }
    Files.createDirectories(deepest);
    Files.writeString(deepest.resolve("Deepest.class"), "deepest");

    VirtualThreadFileOperations.TreeListing tree =
        VirtualThreadFileOperations.listTree(temp.resolve("deep"), false);
    assertEquals(List.of(deepest.resolve("Deepest.class")), tree.files());
    assertEquals(3 * VirtualThreadFileOperations.CONCURRENT_FILE_OPERATIONS + 1, tree.directories().size());

    VirtualThreadFileOperations.deleteTree(temp.resolve("deep"));
    assertFalse(Files.exists(temp.resolve("deep")));
  }

  @Test
  void listEachTreeOfSeveralRootsInOneListing() throws IOException {
    Path first = Files.createDirectories(temp.resolve("first/nested/deeper"));
    Files.writeString(temp.resolve("first/a.class"), "a");
    Files.writeString(first.resolve("b.class"), "b");
    Path second = Files.createDirectories(temp.resolve("second"));
    Files.writeString(second.resolve("c.class"), "c");

    List<VirtualThreadFileOperations.TreeListing> trees =
        VirtualThreadFileOperations.listTrees(
            List.of(temp.resolve("first"), temp.resolve("second")), true);

    assertEquals(
        List.of(temp.resolve("first/a.class"), first.resolve("b.class")),
        trees.get(0).files().stream().sorted().toList());
    assertEquals(
        List.of(
            temp.resolve("first"), temp.resolve("first/nested"), temp.resolve("first/nested/deeper")),
        trees.get(0).directories().stream().sorted().toList());
    assertEquals(List.of(second.resolve("c.class")), trees.get(1).files());
    assertEquals(List.of(second), trees.get(1).directories());
  }

  @Test
  void deleteSeveralTreesAndAFileRootWithoutFollowingLinks() throws IOException {
    Path kept = Files.createDirectories(temp.resolve("kept"));
    Files.writeString(kept.resolve("target.class"), "kept");
    Path firstSession = Files.createDirectories(temp.resolve("sessions/first/gen-0/module"));
    Files.writeString(firstSession.resolve("A.class"), "a");
    Files.createSymbolicLink(firstSession.resolve("linked"), kept);
    Path secondSession = Files.createDirectories(temp.resolve("sessions/second"));
    Files.writeString(secondSession.resolve("B.class"), "b");
    Path fileRoot = Files.writeString(temp.resolve("sessions/stray"), "stray");

    VirtualThreadFileOperations.deleteTrees(
        List.of(
            temp.resolve("sessions/first"), secondSession, fileRoot, temp.resolve("missing")));

    assertFalse(Files.exists(temp.resolve("sessions/first")));
    assertFalse(Files.exists(secondSession));
    assertFalse(Files.exists(fileRoot));
    assertTrue(Files.isRegularFile(kept.resolve("target.class")));
  }
}
