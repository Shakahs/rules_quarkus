package com.clementguillot.quarkifier.model.transport;

import java.io.IOException;
import java.nio.file.Path;

/** Reads and validates {@value BazelApplicationModel#SCHEMA_VERSION} JSON documents. */
public final class BazelApplicationModelReader {

  private BazelApplicationModelReader() {}

  public static BazelApplicationModel read(Path path) throws IOException {
    return validated(
        TransportDocumentMapper.readDocument(
            TransportDocumentMapper.APPLICATION_MODEL_MAPPER, path, BazelApplicationModel.class));
  }

  public static BazelApplicationModel read(String document) {
    return validated(
        TransportDocumentMapper.readDocument(
            TransportDocumentMapper.APPLICATION_MODEL_MAPPER,
            document,
            BazelApplicationModel.class));
  }

  private static BazelApplicationModel validated(BazelApplicationModel model) {
    BazelApplicationModelValidator.validate(model);
    return model;
  }
}
