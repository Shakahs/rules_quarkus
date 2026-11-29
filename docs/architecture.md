# Architecture Overview

`rules_quarkus` provides Bazel-native rules for building and running Quarkus JVM applications. Instead of wrapping Maven/Gradle plugins, it invokes the Quarkus internal build API (`io.quarkus.deployment`) directly through a custom Java tool called the **Quarkifier**. This gives Bazel full control over caching, sandboxing, and dependency tracking.

- **Module**: `com_clementguillot_rules_quarkus`
- **Quarkus versions**: 3.39.5, 3.40.1.2, 4.0.1
- **Version scope**: one configured Quarkus version per Bazel workspace
- **Java**: 25+
- **Bazel**: 7+, 8+, or 9+ (bzlmod only, WORKSPACE not supported)

## Key Design Decisions

| Decision | Rationale |
|---|---|
| Direct Quarkus build API instead of Maven/Gradle wrapper | Avoids shelling out to external build tools; enables proper Bazel action caching and sandboxing |
| Quarkifier as a separate Java binary | Isolates Quarkus deployment classpath from the user's build classpath; can be versioned independently |
| Fast JAR as default, with every Quarkus JVM layout selectable | Keeps the recommended default while exposing Uber, mutable, legacy, and AOT JARs as ordinary Bazel targets |
| Explicit ApplicationModel | A Bazel aspect and resolver catalogs preserve graph/workspace facts before a version-specific Java adapter applies Quarkus semantics |
| Deployment artifact auto-resolution via descriptors and the lock | Module extension scans the lock's runtime closure for exact `deployment-artifact` coordinates and takes their closures from the same lock |
| One generated repository from module extension | Keeps generated rules, model catalogs, and the locked deployment artifacts under `@rules_quarkus` |
| Quarkifier built from source | Each version's deploy jar is a target of this module, built in the application's own graph rather than downloaded |
| Post-processing of Fast_Jar output | Quarkus augmentation output uses raw classpath filenames; post-processing normalizes jar names, classifies boot vs main, and regenerates metadata |

## Three-Layer Architecture

```mermaid
graph TD
    subgraph "User BUILD files"
        JL[java_library targets]
        QA["quarkus_app / quarkus_dev macros"]
    end

    subgraph "Starlark Rule Layer"
        QA_IMPL["quarkus_app_rule (quarkus_app_impl.bzl)"]
        QD_IMPL["quarkus_dev_rule (quarkus_dev_impl.bzl)"]
        PROVIDERS["QuarkusAppInfo provider"]
        MODEL_ASPECT["application_model_aspect.bzl"]
        MODEL_ASSEMBLY["model_assembly.bzl"]
    end

    subgraph "Module Extension Layer"
        EXT["extensions.bzl — quarkus module extension"]
        RULES_REPO["@rules_quarkus (unified repo)"]
    end

    subgraph "Quarkifier Tool (Java)"
        LAUNCHER["QuarkifierLauncher"]
        CONFIG["QuarkifierConfig"]
        SCANNER["ExtensionScanner"]
        MODEL_ADAPTER["ExplicitApplicationModelBuilder"]
        EXECUTOR["AugmentationExecutor"]
        DEVMODE["DevModeLauncher"]
    end

    JL --> QA
    QA --> RULES_REPO
    RULES_REPO --> QA_IMPL
    RULES_REPO --> QD_IMPL
    QA_IMPL --> PROVIDERS
    QA_IMPL --> MODEL_ASPECT
    MODEL_ASPECT --> MODEL_ASSEMBLY
    EXT --> RULES_REPO
    LAUNCHER --> CONFIG
    LAUNCHER --> SCANNER
    LAUNCHER --> MODEL_ADAPTER
    LAUNCHER --> EXECUTOR
    EXECUTOR --> DEVMODE
```

## Module Extension System

The `quarkus` module extension (`quarkus/extensions.bzl`) creates a single unified repository:

Current limitation: the extension consumes the first `quarkus.toolchain()` tag and creates a fixed repository name (`@rules_quarkus`). This means version selection is workspace-wide; one workspace cannot currently build different Quarkus versions side by side.

### @rules_quarkus

A single generated repository containing everything needed to build Quarkus applications:

- **`quarkus/defs.bzl`** — public API macros (`quarkus_app`, `quarkus_test`,
  `quarkus_integration_test`) with toolchain-specific defaults injected
  (Quarkus version, the `//quarkifier:quarkifier_<minor>_deploy.jar` target of this
  module, deployment deps)
- **`model/`** — strict runtime, deployment, and platform catalogs used by the hermetic model-assembly action
- **`deployment/`** — deployment jars and their closures, taken from the workspace's `maven_install.json`. The lock's runtime closure is scanned for `META-INF/quarkus-extension.properties`; each exact descriptor-declared deployment coordinate must be in the lock, so nothing is resolved outside it or guessed from artifact names. Produces two `java_library` targets:
  - `:core` — the closures of `quarkus-bootstrap-maven-resolver` and `quarkus-core-deployment` (used for the dev jar manifest classpath)
  - `:all` — all deployment jars including extension-specific deployment jars and conditional dev dependencies

Deployment jars are downloaded straight into the generated repository, each with
the lock's URL and checksum, in Maven directory layout: that is the layout Dev UI
version extraction needs.

## Explicit ApplicationModel flow

Every lifecycle rule applies the same internal aspect to its ordinary
`java_library` graph. The aspect emits small, version-independent target
fragments containing direct edges, artifact outputs, source/resources, build
files, workspace identity, and local-extension aliases. A hermetic action joins
those fragments with the generated resolver catalogs and validates
`quarkus-bazel-model-v1`.

The Quarkifier reads that contract and uses the adapter compiled for the chosen
Quarkus line to construct `ApplicationModel`. It does not infer graph edges from
jar names or embedded POMs on this path. Normal, dev, test, and native-sources
all use this boundary; only lifecycle-specific root/test facts differ.

See [ADR 0001](adr/0001-explicit-application-model.md) for the ownership and DX
invariants.

The aspect normalizes each workspace target's runtime JARs into a canonical
class directory. For archives already marked with `META-INF/beans.xml` or an
input Jandex index, this action generates `META-INF/jandex.idx` using the locked
Jandex library. It indexes the merged classes in deterministic order, replacing
partial indexes from language-specific input JARs. Unmarked archives stay
unindexed: adding an index would change Quarkus's archive discovery. Bazel
caches the directory and its index together. The supported Quarkus versions
ignore saved indexes on the directory path in `ApplicationArchiveBuildStep`.
The generated deployment repository applies `quarkus/patches/directory_indexes.patch`
to checksum-pinned upstream sources, compiles that class against the locked
deployment dependencies and uses `java_single_jar` to replace it in the original
deployment JAR. The correction delegates to Quarkus's existing `IndexingUtil.indexTree`:
compatible saved indexes are read; directories without indexes and directories
with resource exclusions are indexed by Quarkus. Quarkus still owns
application-root indexing, augmentation and runtime initialization.

## Build Flow

```mermaid
sequenceDiagram
    participant User
    participant Bazel
    participant quarkus_app_rule
    participant Quarkifier as QuarkifierLauncher
    participant QuarkusAPI as io.quarkus.deployment

    User->>Bazel: bazel build //:my_app
    Bazel->>quarkus_app_rule: Resolve deps, collect classpath
    quarkus_app_rule->>quarkus_app_rule: Collect runtime + deployment classpath via JavaInfo
    quarkus_app_rule->>Quarkifier: ctx.actions.run(java -jar quarkifier_<minor>_deploy.jar ...)
    Quarkifier->>Quarkifier: 1. Parse CLI args → QuarkifierConfig
    Quarkifier->>Quarkifier: 2. Read and validate explicit v1 model
    Quarkifier->>Quarkifier: 3. Check invocation mode and embedded tool version
    Quarkifier->>QuarkusAPI: 4. Adapt ApplicationModel, run augmentation
    QuarkusAPI-->>Quarkifier: Raw Fast_Jar output
    Quarkifier->>Quarkifier: 5. Post-process output
    Quarkifier-->>quarkus_app_rule: Complete Fast_Jar directory
    quarkus_app_rule->>quarkus_app_rule: Generate launcher.sh
    quarkus_app_rule-->>Bazel: DefaultInfo + QuarkusAppInfo
```

## Quarkifier Pipeline

See [Quarkifier Tool Reference](quarkifier.md) for the full pipeline details.

The pipeline in brief:

1. **CLI parsing** → `QuarkifierConfig` record
2. **Explicit model validation** → checks schema, graph invariants, mode, and tool version
3. **Deployment resolution** → matches extensions to `-deployment` jars
4. **Version checking** → warns on mismatches against expected Quarkus version
5. **Augmentation** → builds `ApplicationModel`, runs `QuarkusBootstrap` → `AugmentAction`
6. **Post-processing** → `assembleLibDirectories`, `assembleResourcesJar`, `regenerateApplicationDat`, `fixRunnerManifest`

For DEV mode, step 5 delegates to `DevModeLauncher` instead. See [Dev Mode](dev-mode.md).

## Fast JAR Output Structure

```
output-dir/
└── quarkus-app/
    ├── quarkus-run.jar                 # Thin launcher jar (manifest with Class-Path)
    ├── quarkus/
    │   ├── quarkus-application.dat     # Serialized application metadata (regenerated)
    │   ├── generated-bytecode.jar      # Augmentation-generated classes
    │   └── transformed-bytecode.jar    # Transformed application classes
    ├── app/
    │   ├── *.jar                       # Application class jars
    │   └── resources.jar               # User resources (application.properties, etc.)
    └── lib/
        ├── main/
        │   └── *.jar                   # Runtime dependency jars (groupId.artifactId-version.jar)
        └── boot/
            └── *.jar                   # Bootstrap jars (parent-first for LogManager)
```

Jars in `lib/boot/` are loaded by the parent classloader (before the main app classloader). This is critical for JBoss LogManager to intercept JUL before any other logging framework initializes. The `quarkus-run.jar` manifest `Class-Path` points to these boot jars.

## QuarkusAppInfo Provider

Custom Starlark provider that carries augmentation metadata between rules:

```starlark
QuarkusAppInfo = provider(
    fields = {
        "output_dir":              "Directory containing the selected package",
        "package_type":            "Canonical Quarkus JVM package type",
        "runner_path":             "Executable JAR path relative to output_dir",
        "fast_jar_dir":            "Deprecated compatibility alias for output_dir",
        "application_classpath":   "Depset of runtime classpath jars",
        "source_dirs":             "Depset of source directories (for dev mode)",
        "quarkus_version":         "String: Quarkus version used",
    },
)
```

## Project Structure

```
rules_quarkus/
├── MODULE.bazel                    # Module: com_clementguillot_rules_quarkus
├── quarkus/
│   ├── defs.bzl                    # Re-exports for toolchains repo
│   ├── extensions.bzl              # Bzlmod module extension (creates 3 repos)
│   ├── providers.bzl               # QuarkusAppInfo provider
│   └── private/
│       ├── quarkus_app_impl.bzl    # quarkus_app rule implementation
│       ├── quarkus_dev_impl.bzl    # quarkus_dev rule implementation
│       ├── quarkus_test_impl.bzl   # unit and integration test rule implementation
│       ├── classpath_utils.bzl     # collect_runtime_classpath, collect_source_dirs
│       ├── launcher.sh.tpl         # Production launcher script template
│       ├── dev_launcher.sh.tpl     # Dev mode launcher script template
│       └── versions.bzl            # SUPPORTED_VERSIONS, RULES_VERSION, etc.
├── quarkifier/
│   ├── BUILD.bazel                 # java_library, java_binary, java_test targets
│   └── src/
│       ├── main/java/...           # Quarkifier tool source (shared across versions)
│       ├── main/java_3_39/...      # Version-specific source for Quarkus 3.39
│       ├── main/java_3_40/...      # Version-specific source for Quarkus 3.40
│       ├── main/java_4_0/...       # Version-specific source for Quarkus 4.0
│       └── test/java/...           # Unit + property-based tests
├── examples/
│   ├── helloworld_3_39/            # Example project using Quarkus 3.39
│   ├── helloworld_3_40/            # Example project using Quarkus 3.40
│   └── helloworld_4_0/             # Example project using Quarkus 4.0
└── e2e/smoke/                      # E2E smoke tests (bzlmod, Bazel 7/8/9)
```
