package com.clementguillot.quarkifier.testing.application;

/** A test fixture library only {@code FixtureLibraryRequestTest}'s target depends on. */
public final class RequestFixtureLibrary {
  private RequestFixtureLibrary() {}

  public static String describeFixture() {
    return "request fixture";
  }
}
