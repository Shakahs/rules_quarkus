package com.clementguillot.quarkifier.model.transport;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.cfg.EnumFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The JSON mapping of the model transport's versioned documents, which fails closed: a document
 * holds exactly its record's fields, each once, with a value of the field's own JSON type, a
 * {@code null} only where a field is annotated nullable, and nothing after its value.
 *
 * <p>Each mapper is configured once and then only used, so it is shared by every thread.
 */
final class TransportDocumentMapper {

  /** The deepest nesting a transport document may hold. */
  private static final int MAX_NESTING_DEPTH = 128;

  /** Maps {@value BazelApplicationModel#SCHEMA_VERSION} documents, of at most 16 MiB. */
  static final ObjectMapper APPLICATION_MODEL_MAPPER = strictMapper(16L * 1024L * 1024L);

  /** Maps the aspects' target fragments and the generated catalogs, of at most 64 MiB. */
  static final ObjectMapper MODEL_INPUT_MAPPER = strictMapper(64L * 1024L * 1024L);

  private TransportDocumentMapper() {}

  private static ObjectMapper strictMapper(long maxDocumentBytes) {
    JsonFactory factory =
        JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(
                StreamReadConstraints.builder()
                    .maxDocumentLength(maxDocumentBytes)
                    .maxNestingDepth(MAX_NESTING_DEPTH)
                    .build())
            .build();
    JsonMapper mapper =
        JsonMapper.builder(factory)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            // The wire names an enum constant by its lowercased name: "runtime_deps".
            .enable(EnumFeature.WRITE_ENUMS_TO_LOWERCASE)
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            // A null value or element is invalid unless its field says otherwise.
            .defaultSetterInfo(JsonSetter.Value.construct(Nulls.FAIL, Nulls.FAIL))
            .build();
    // A string field takes a JSON string only, never a number or a boolean.
    mapper
        .coercionConfigFor(LogicalType.Textual)
        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
    return mapper;
  }

  /** Reads the document at {@code path} as {@code type}, streaming it from the file. */
  static <T> T readDocument(ObjectMapper mapper, Path path, Class<T> type) throws IOException {
    try (InputStream input = Files.newInputStream(path)) {
      return mapper.readValue(input, type);
    } catch (JsonProcessingException invalid) {
      throw invalidDocument(path.toString(), invalid);
    }
  }

  /** Reads {@code document} as {@code type}. */
  static <T> T readDocument(ObjectMapper mapper, String document, Class<T> type) {
    try {
      return mapper.readValue(document, type);
    } catch (JsonProcessingException invalid) {
      throw invalidDocument("the document", invalid);
    }
  }

  /**
   * Reads the input document at {@code path} as {@code type}, once its {@code schemaVersion} is
   * {@code schema}: the version identifies the document and is no field of its record.
   */
  static <T> T readVersionedDocument(Path path, String schema, Class<T> type) throws IOException {
    try (InputStream input = Files.newInputStream(path)) {
      return bindVersionedDocument(MODEL_INPUT_MAPPER.readTree(input), schema, type);
    } catch (JsonProcessingException invalid) {
      throw invalidDocument(path.toString(), invalid);
    }
  }

  /** Reads the input {@code document} as {@code type}, as {@link #readVersionedDocument} does. */
  static <T> T readVersionedDocument(String document, String schema, Class<T> type) {
    try {
      return bindVersionedDocument(MODEL_INPUT_MAPPER.readTree(document), schema, type);
    } catch (JsonProcessingException invalid) {
      throw invalidDocument("the document", invalid);
    }
  }

  private static <T> T bindVersionedDocument(JsonNode root, String schema, Class<T> type)
      throws JsonProcessingException {
    if (!(root instanceof ObjectNode document)) {
      throw problem("$", "expected an object");
    }
    JsonNode version = document.remove("schemaVersion");
    if (version == null) {
      throw problem("$", "missing required field 'schemaVersion'");
    }
    if (!version.isTextual() || !schema.equals(version.textValue())) {
      throw problem("$.schemaVersion", "expected '" + schema + "', got " + version);
    }
    return MODEL_INPUT_MAPPER.treeToValue(document, type);
  }

  /** Writes {@code value} as one compact JSON document ending with a line feed. */
  static String writeDocument(ObjectMapper mapper, Object value) {
    try {
      return mapper.writeValueAsString(value) + "\n";
    } catch (JsonProcessingException unwritable) {
      throw new BazelApplicationModelException("Cannot write the model document", unwritable);
    }
  }

  static BazelApplicationModelException problem(String path, String message) {
    return new BazelApplicationModelException("Invalid model document at " + path + ": " + message);
  }

  static void nonBlank(String value, String path) {
    if (value == null || value.isBlank()) {
      throw problem(path, "must not be blank");
    }
  }

  private static BazelApplicationModelException invalidDocument(
      String source, JsonProcessingException invalid) {
    return new BazelApplicationModelException(
        "Invalid model document " + source + ": " + invalid.getOriginalMessage(), invalid);
  }
}
