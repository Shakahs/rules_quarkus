package com.clementguillot.quarkifier.codegen;

import com.clementguillot.quarkifier.CodeGenerationException;
import com.clementguillot.quarkifier.file.VirtualThreadFileOperations;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/** Deterministic packaging for generated sources and stable provider work products. */
final class CodeGenerationOutputs {

  private static final long DETERMINISTIC_ZIP_TIME = 0L;

  private CodeGenerationOutputs() {}

  static void packageOutputs(Path generatedSourcesDir, Path sourceJar, Path auxiliaryOutputDir)
      throws IOException, CodeGenerationException {
    List<Path> javaSources = new ArrayList<>();
    List<Path> auxiliaryFiles = new ArrayList<>();
    List<Path> unsupportedSources = new ArrayList<>();
    for (Path path : VirtualThreadFileOperations.listTree(generatedSourcesDir, true).files()) {
      String name = path.getFileName().toString();
      if (name.endsWith(".java")) {
        javaSources.add(path);
      } else if (name.endsWith(".kt") || name.endsWith(".scala")) {
        unsupportedSources.add(path);
      } else {
        auxiliaryFiles.add(path);
      }
    }
    if (!unsupportedSources.isEmpty()) {
      throw new CodeGenerationException(
          "Generated Kotlin/Scala sources are not supported yet: " + unsupportedSources);
    }
    Comparator<Path> relativeOrder =
        Comparator.comparing(path -> generatedSourcesDir.relativize(path).toString());
    javaSources.sort(relativeOrder);
    auxiliaryFiles.sort(relativeOrder);

    // The sources are read concurrently and written to the jar in their sorted order.
    try (JarOutputStream jar =
        new JarOutputStream(new BufferedOutputStream(Files.newOutputStream(sourceJar)))) {
      VirtualThreadFileOperations.scatterAndGatherEachFile(
          javaSources,
          Files::readAllBytes,
          (source, content) -> {
            String entryName = generatedSourcesDir.relativize(source).toString().replace('\\', '/');
            JarEntry entry = new JarEntry(entryName);
            entry.setTime(DETERMINISTIC_ZIP_TIME);
            jar.putNextEntry(entry);
            jar.write(content);
            jar.closeEntry();
          });
    }

    copyFiles(generatedSourcesDir, auxiliaryFiles, auxiliaryOutputDir);
  }

  static void copyStableWorkOutputs(Path workDir, Path workOutputDir) throws IOException {
    Files.createDirectories(workOutputDir);
    // Providers commonly stage native tools and randomized wrapper scripts in workDir. They are
    // transient implementation details, unlike descriptor sets and other stable non-executable
    // products: each file is checked on a virtual thread of its own.
    List<Path> stableOutputs = new ArrayList<>();
    VirtualThreadFileOperations.scatterAndGatherEachFile(
        VirtualThreadFileOperations.listTree(workDir, false).files(),
        path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && !Files.isExecutable(path),
        (path, stable) -> {
          if (stable) {
            stableOutputs.add(path);
          }
        });
    stableOutputs.sort(Comparator.comparing(path -> workDir.relativize(path).toString()));
    copyFiles(workDir, stableOutputs, workOutputDir);
  }

  /**
   * Copies each of {@code files}, under {@code sourceDir}, to the same relative path under {@code
   * targetDir}, replacing what is there: each file on a virtual thread of its own, which first
   * creates the file's directory.
   */
  private static void copyFiles(Path sourceDir, List<Path> files, Path targetDir)
      throws IOException {
    VirtualThreadFileOperations.applyToEachFile(
        files,
        file -> {
          Path target = targetDir.resolve(sourceDir.relativize(file));
          Files.createDirectories(target.getParent());
          Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
        });
  }
}
