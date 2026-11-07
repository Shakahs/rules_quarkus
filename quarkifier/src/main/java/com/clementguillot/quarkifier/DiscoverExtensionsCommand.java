package com.clementguillot.quarkifier;

import com.clementguillot.quarkifier.extension.ExtensionInfo;
import com.clementguillot.quarkifier.extension.ExtensionScanner;
import com.clementguillot.quarkifier.extension.ExtensionScanner.ArtifactInput;
import com.clementguillot.quarkifier.file.TabSeparatedManifestReader;
import com.clementguillot.quarkifier.model.transport.BazelModelInputs.ExtensionDescriptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/** Finds exact descriptor metadata declared by runtime extension jars. */
@Command(
    name = "discover-extensions",
    description = "Read exact metadata from runtime extension descriptors.",
    mixinStandardHelpOptions = true)
public final class DiscoverExtensionsCommand implements Callable<Integer> {

  /** Writes the descriptor catalog, indented for a reader of the repository's files. */
  private static final ObjectMapper CATALOG_MAPPER =
      JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

  @Option(
      names = "--classpath-file",
      description = "UTF-8 file containing one runtime jar path per line.")
  private Path classpathFile;

  @Option(
      names = "--artifacts-file",
      description = "UTF-8 tab-delimited runtime coordinate/jar path manifest.")
  private Path artifactsFile;

  @Option(
      names = "--output",
      required = true,
      description = "Output file containing one exact deployment coordinate per line.")
  private Path output;

  @Option(
      names = "--descriptor-output",
      description = "Optional deterministic JSON catalog containing all descriptor metadata.")
  private Path descriptorOutput;

  @Override
  public Integer call() throws IOException {
    if ((classpathFile == null) == (artifactsFile == null)) {
      throw new IllegalArgumentException(
          "Exactly one of --classpath-file or --artifacts-file must be supplied");
    }
    List<ExtensionInfo> extensions;
    if (artifactsFile != null) {
      extensions = ExtensionScanner.scanArtifacts(readArtifacts(artifactsFile));
    } else {
      List<Path> runtimeJars =
          Files.readAllLines(classpathFile, StandardCharsets.UTF_8).stream()
              .map(String::trim)
              .filter(line -> !line.isEmpty())
              .map(Path::of)
              .toList();
      extensions = ExtensionScanner.scan(runtimeJars);
    }
    List<String> deploymentArtifacts =
        extensions.stream()
            .map(extension -> extension.deploymentArtifact())
            .distinct()
            .sorted()
            .toList();
    Path parent = output.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Files.write(output, deploymentArtifacts, StandardCharsets.UTF_8);
    if (descriptorOutput != null) {
      writeDescriptorCatalog(extensions, descriptorOutput);
    }
    return 0;
  }

  private static List<ArtifactInput> readArtifacts(Path path) throws IOException {
    var result = new java.util.ArrayList<ArtifactInput>();
    for (Map.Entry<String, String> entry : TabSeparatedManifestReader.readEntries(path)) {
      result.add(new ArtifactInput(entry.getKey(), Path.of(entry.getValue())));
    }
    return List.copyOf(result);
  }

  private static void writeDescriptorCatalog(List<ExtensionInfo> extensions, Path path)
      throws IOException {
    Map<String, ExtensionInfo> byRuntime = new TreeMap<>();
    for (ExtensionInfo extension : extensions) {
      ExtensionInfo previous = byRuntime.putIfAbsent(extension.runtimeArtifact(), extension);
      if (previous != null && !sameDescriptor(previous, extension)) {
        throw new IllegalArgumentException(
            "Runtime artifact "
                + extension.runtimeArtifact()
                + " resolves to conflicting Quarkus extension descriptors");
      }
    }
    var catalog =
        new ExtensionDescriptorCatalog(
            "quarkus-extension-descriptors-v1",
            byRuntime.values().stream()
                .map(
                    extension ->
                        new ExtensionDescriptor(
                            extension.runtimeArtifact(),
                            extension.deploymentArtifact(),
                            extension.conditionalDependencies(),
                            extension.conditionalDevDependencies(),
                            extension.dependencyConditions()))
                .toList());
    Path parent = path.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    try (OutputStream output = Files.newOutputStream(path)) {
      CATALOG_MAPPER.writeValue(output, catalog);
    }
  }

  /** The descriptor catalog document the repository rule reads. */
  private record ExtensionDescriptorCatalog(
      String schemaVersion, List<ExtensionDescriptor> extensions) {}

  private static boolean sameDescriptor(ExtensionInfo left, ExtensionInfo right) {
    return left.deploymentArtifact().equals(right.deploymentArtifact())
        && left.conditionalDependencies().equals(right.conditionalDependencies())
        && left.conditionalDevDependencies().equals(right.conditionalDevDependencies())
        && left.dependencyConditions().equals(right.dependencyConditions());
  }
}
