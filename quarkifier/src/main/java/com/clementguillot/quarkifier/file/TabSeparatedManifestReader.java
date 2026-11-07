package com.clementguillot.quarkifier.file;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

/**
 * Reads the two-column, tab-separated manifests the rules and the Quarkifier write: one {@code
 * <key>\t<value>} line per entry, with no quoting, as Commons CSV parses them.
 */
public final class TabSeparatedManifestReader {

  /** Tab-separated, unquoted fields, as Starlark writes them; empty lines hold no entry. */
  private static final CSVFormat TAB_SEPARATED_ENTRIES =
      CSVFormat.DEFAULT.builder()
          .setDelimiter('\t')
          .setQuote(null)
          .setRecordSeparator('\n')
          .setIgnoreEmptyLines(true)
          .get();

  private TabSeparatedManifestReader() {}

  /**
   * The entries of the manifest {@code file}, in file order, read as they stream from it.
   *
   * @throws IOException if the file cannot be read, or a line is not a non-empty key and value
   */
  public static List<Map.Entry<String, String>> readEntries(Path file) throws IOException {
    try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      return readEntries(reader, file.toString());
    }
  }

  /**
   * The entries {@code reader} streams, in order.
   *
   * @param source what the entries come from, for a failure's message
   * @throws IOException if a line is not a non-empty key and value
   */
  public static List<Map.Entry<String, String>> readEntries(Reader reader, String source)
      throws IOException {
    var entries = new ArrayList<Map.Entry<String, String>>();
    try (CSVParser parser = TAB_SEPARATED_ENTRIES.parse(reader)) {
      for (CSVRecord entry : parser) {
        if (entry.size() != 2 || entry.get(0).isEmpty() || entry.get(1).isEmpty()) {
          throw new IOException(
              source
                  + " holds an entry that is no tab-separated key and value at line "
                  + parser.getCurrentLineNumber()
                  + ": "
                  + String.join("\t", entry.values()));
        }
        entries.add(Map.entry(entry.get(0), entry.get(1)));
      }
    }
    return List.copyOf(entries);
  }
}
