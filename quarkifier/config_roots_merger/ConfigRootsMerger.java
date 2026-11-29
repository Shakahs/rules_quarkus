package com.clementguillot.quarkifier.packaging;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.zip.ZipFile;

/** Collects the annotation processor's config root registrations in runtime classpath order. */
public final class ConfigRootsMerger {
  private static final String CONFIG_ROOTS = "META-INF/quarkus-config-roots.list";

  private ConfigRootsMerger() {}

  public static void main(String[] args) throws IOException {
    try (var parameters = Files.newBufferedReader(Path.of(args[0].substring(1)))) {
      Path output = Path.of(parameters.readLine());
      Set<String> configRoots = new LinkedHashSet<>();
      for (String jar; (jar = parameters.readLine()) != null; ) {
        try (ZipFile archive = new ZipFile(jar)) {
          var entry = archive.getEntry(CONFIG_ROOTS);
          if (entry != null) {
            try (var roots = new BufferedReader(new InputStreamReader(
                archive.getInputStream(entry), StandardCharsets.UTF_8))) {
              for (String root; (root = roots.readLine()) != null; ) {
                configRoots.add(root);
              }
            }
          }
        }
      }
      if (configRoots.isEmpty()) {
        throw new IOException("No Quarkus configuration roots on the Quarkifier classpath");
      }
      Files.createDirectories(output.getParent());
      Files.writeString(output, String.join("\n", configRoots) + "\n", StandardCharsets.UTF_8);
    }
  }
}
