package com.clementguillot.quarkifier.file;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.StringReader;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TabSeparatedManifestReaderTest {

  @Test
  void readKeysAndValuesInFileOrderSkippingEmptyLines() throws IOException {
    assertEquals(
        List.of(
            Map.entry("bazel-out/lib.jar", "_main/lib.jar"),
            Map.entry("external/a \"quoted\" name.jar", "a \"quoted\" name.jar")),
        TabSeparatedManifestReader.readEntries(
            new StringReader(
                "bazel-out/lib.jar\t_main/lib.jar\n\n"
                    + "external/a \"quoted\" name.jar\ta \"quoted\" name.jar\n"),
            "manifest"));
  }

  @Test
  void rejectAnEntryWithoutAValue() {
    assertThrows(
        IOException.class,
        () -> TabSeparatedManifestReader.readEntries(new StringReader("lone-key\n"), "manifest"));
  }

  @Test
  void rejectAnEntryWithAThirdField() {
    assertThrows(
        IOException.class,
        () ->
            TabSeparatedManifestReader.readEntries(
                new StringReader("key\tvalue\textra\n"), "manifest"));
  }

  @Test
  void rejectAnEntryWithAnEmptyKey() {
    assertThrows(
        IOException.class,
        () -> TabSeparatedManifestReader.readEntries(new StringReader("\tvalue\n"), "manifest"));
  }
}
