package com.clementguillot.quarkifier.augmentation;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FastJarImageLayerTest {
  @TempDir Path packageDirectory;

  @TempDir Path layerDirectory;

  /** One tar entry, as the image runtime unpacks it. */
  private record LayerEntry(
      String name, long modificationSeconds, int mode, long userId, long groupId, byte[] content) {}

  @Test
  void givesEachJarTheModificationTimeItsAotCacheRecorded() throws Exception {
    Path aotPackage = Files.createDirectories(packageDirectory.resolve("quarkus-app"));
    Files.writeString(aotPackage.resolve("app.aot"), "cache");
    Path runner = Files.writeString(aotPackage.resolve("quarkus-run.jar"), "runner");
    Path dependency =
        Files.writeString(
            Files.createDirectories(aotPackage.resolve("lib")).resolve("dependency.jar"), "dep");
    Files.writeString(packageDirectory.resolve("quarkus-artifact.properties"), "type=jar");
    Files.setLastModifiedTime(runner, FileTime.from(Instant.ofEpochSecond(1700000001)));
    Files.setLastModifiedTime(dependency, FileTime.from(Instant.ofEpochSecond(1700000002)));
    AotCachePackage.recordJarTimestamps(aotPackage);
    // Bazel's artifact transport loses the times the cache recorded.
    Files.setLastModifiedTime(runner, FileTime.from(Instant.EPOCH));
    Files.setLastModifiedTime(dependency, FileTime.from(Instant.EPOCH));
    Path layer = layerDirectory.resolve("layer.tar");

    FastJarImageLayer.write(packageDirectory, layer);

    List<LayerEntry> entries = readLayer(layer);
    assertEquals(
        List.of(
            "deployments/",
            "deployments/quarkus-app/",
            "deployments/quarkus-app/app.aot",
            "deployments/quarkus-app/app.aot.jar-timestamps",
            "deployments/quarkus-app/lib/",
            "deployments/quarkus-app/lib/dependency.jar",
            "deployments/quarkus-app/quarkus-run.jar",
            "deployments/quarkus-artifact.properties"),
        entries.stream().map(LayerEntry::name).toList());
    LayerEntry runnerEntry = entries.get(6);
    assertEquals(1700000001, runnerEntry.modificationSeconds());
    assertEquals(TarArchiveEntry.DEFAULT_FILE_MODE, runnerEntry.mode());
    assertEquals(0, runnerEntry.userId());
    assertEquals(0, runnerEntry.groupId());
    assertArrayEquals("runner".getBytes(), runnerEntry.content());
    assertEquals(1700000002, entries.get(5).modificationSeconds());
    assertEquals(0, entries.get(2).modificationSeconds());
    assertEquals(TarArchiveEntry.DEFAULT_DIR_MODE, entries.get(4).mode());
  }

  @Test
  void writesThePackageOfAnApplicationWithoutAnAotCache() throws Exception {
    Files.writeString(
        Files.createDirectories(packageDirectory.resolve("quarkus-app")).resolve("quarkus-run.jar"),
        "runner");
    Path layer = layerDirectory.resolve("layer.tar");

    FastJarImageLayer.write(packageDirectory, layer);

    LayerEntry runnerEntry = readLayer(layer).get(2);
    assertEquals("deployments/quarkus-app/quarkus-run.jar", runnerEntry.name());
    assertEquals(0, runnerEntry.modificationSeconds());
  }

  private static List<LayerEntry> readLayer(Path layer) throws IOException {
    List<LayerEntry> entries = new ArrayList<>();
    try (var tar = new TarArchiveInputStream(Files.newInputStream(layer))) {
      for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
        entries.add(
            new LayerEntry(
                entry.getName(),
                entry.getLastModifiedTime().toInstant().getEpochSecond(),
                entry.getMode(),
                entry.getLongUserId(),
                entry.getLongGroupId(),
                tar.readAllBytes()));
      }
    }
    return entries;
  }
}
