package com.clementguillot.quarkifier.augmentation;

import io.quarkus.bootstrap.runner.SerializedApplication;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;

/** Writes Quarkus 4.0 application metadata. */
public final class ApplicationDatWriterImpl implements ApplicationDatWriter {
  @Override
  public void write(OutputStream os, String mainClass, Path applicationRoot,
      List<Path> classPath, List<Path> parentFirst) throws IOException {
    SerializedApplication.write(os, mainClass, applicationRoot, classPath, parentFirst);
  }
}
