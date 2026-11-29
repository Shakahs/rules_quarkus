package com.clementguillot.quarkifier.dev;

import io.quarkus.bootstrap.app.ApplicationModelSerializer;
import io.quarkus.bootstrap.model.ApplicationModel;
import java.io.IOException;
import java.nio.file.Path;

/** Serializes a Quarkus 4.0 application model. */
public final class AppModelSerializerImpl implements AppModelSerializerStrategy {
  @Override
  public void serialize(ApplicationModel appModel, Path output) throws IOException {
    ApplicationModelSerializer.serialize(appModel, output);
  }
}
