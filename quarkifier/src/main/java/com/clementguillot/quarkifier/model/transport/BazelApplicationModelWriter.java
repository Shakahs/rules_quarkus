package com.clementguillot.quarkifier.model.transport;

import com.clementguillot.quarkifier.model.transport.BazelApplicationModel.ArtifactCoordinates;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel.ArtifactKey;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel.DependencyEdge;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel.Node;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel.Platform;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel.PlatformRelease;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel.SourceSet;
import com.clementguillot.quarkifier.model.transport.BazelApplicationModel.WorkspaceModule;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Canonical JSON writer for the Bazel application-model transport: every list the model holds as
 * a set is sorted, and the map's keys are ({@link TransportDocumentMapper}), so one model has one
 * document whatever order Bazel produced it in.
 */
public final class BazelApplicationModelWriter {

  private static final Comparator<ArtifactCoordinates> COORDINATE_ORDER =
      Comparator.comparing(ArtifactCoordinates::groupId)
          .thenComparing(ArtifactCoordinates::artifactId)
          .thenComparing(ArtifactCoordinates::classifier)
          .thenComparing(ArtifactCoordinates::type)
          .thenComparing(ArtifactCoordinates::version);
  private static final Comparator<ArtifactKey> ARTIFACT_KEY_ORDER =
      Comparator.comparing(ArtifactKey::groupId).thenComparing(ArtifactKey::artifactId);
  private static final Comparator<DependencyEdge> EDGE_ORDER =
      Comparator.comparing(DependencyEdge::targetId)
          .thenComparing(edge -> wireName(edge.relation()))
          .thenComparing(edge -> wireName(edge.scope()));
  private static final Comparator<PlatformRelease> RELEASE_ORDER =
      Comparator.comparing(PlatformRelease::platformKey)
          .thenComparing(PlatformRelease::stream)
          .thenComparing(PlatformRelease::version);

  private BazelApplicationModelWriter() {}

  public static void write(BazelApplicationModel model, Path path) throws IOException {
    Files.writeString(path, toJson(model), StandardCharsets.UTF_8);
  }

  public static String toJson(BazelApplicationModel model) {
    BazelApplicationModelValidator.validate(model);
    return TransportDocumentMapper.writeDocument(
        TransportDocumentMapper.APPLICATION_MODEL_MAPPER, canonical(model));
  }

  private static BazelApplicationModel canonical(BazelApplicationModel model) {
    Platform platform = model.platform();
    return new BazelApplicationModel(
        model.schemaVersion(),
        model.producer(),
        model.quarkusVersion(),
        model.mode(),
        model.applicationId(),
        sorted(
            model.nodes().stream().map(BazelApplicationModelWriter::canonical).toList(),
            Comparator.comparing(Node::id)),
        sorted(
            model.workspaceModules().stream().map(BazelApplicationModelWriter::canonical).toList(),
            Comparator.comparing(WorkspaceModule::id)),
        new Platform(
            sorted(platform.imports(), COORDINATE_ORDER),
            platform.properties(),
            sorted(
                platform.releases().stream().map(BazelApplicationModelWriter::canonical).toList(),
                RELEASE_ORDER)));
  }

  /** A node, its artifact paths kept in classpath order. */
  private static Node canonical(Node node) {
    return new Node(
        node.id(),
        node.kind(),
        node.coordinates(),
        node.paths(),
        sorted(
            node.dependencies().stream()
                .map(
                    edge ->
                        new DependencyEdge(
                            edge.targetId(),
                            edge.relation(),
                            edge.scope(),
                            edge.optional(),
                            sorted(edge.exclusions(), ARTIFACT_KEY_ORDER)))
                .toList(),
            EDGE_ORDER),
        node.classpath(),
        node.workspaceModuleId(),
        node.bazelLabel());
  }

  private static WorkspaceModule canonical(WorkspaceModule module) {
    return new WorkspaceModule(
        module.id(),
        module.bazelLabel(),
        module.moduleDir(),
        module.buildDir(),
        module.buildFile(),
        sorted(
            module.sourceSets().stream().map(BazelApplicationModelWriter::canonical).toList(),
            Comparator.comparing(SourceSet::classifier)),
        sorted(module.directDependencyIds(), Comparator.naturalOrder()),
        sorted(module.dependencyConstraints(), ARTIFACT_KEY_ORDER),
        sorted(module.testClasspathExclusions(), ARTIFACT_KEY_ORDER),
        sorted(module.additionalTestClasspathElements(), Comparator.naturalOrder()),
        module.parentId());
  }

  private static SourceSet canonical(SourceSet sourceSet) {
    return new SourceSet(
        sourceSet.classifier(),
        sorted(sourceSet.sourceDirectories(), Comparator.naturalOrder()),
        sorted(sourceSet.resourceDirectories(), Comparator.naturalOrder()),
        sorted(sourceSet.outputDirectories(), Comparator.naturalOrder()),
        sorted(sourceSet.generatedSourceDirectories(), Comparator.naturalOrder()),
        sorted(sourceSet.generatedResourceDirectories(), Comparator.naturalOrder()));
  }

  private static PlatformRelease canonical(PlatformRelease release) {
    return new PlatformRelease(
        release.platformKey(),
        release.stream(),
        release.version(),
        sorted(release.memberBoms(), COORDINATE_ORDER));
  }

  private static <T> List<T> sorted(List<T> values, Comparator<? super T> order) {
    return values.stream().sorted(order).toList();
  }

  private static String wireName(Enum<?> value) {
    return value.name().toLowerCase(Locale.ROOT);
  }
}
