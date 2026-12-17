"""Bzlmod module extension for configuring the Quarkus toolchain.

Scans the exact runtime jars pinned by maven_install.json for Quarkus extension
descriptors and materializes their declared build-time artifacts from that
same lock with Bazel's checksum-verified Maven downloader.

Produces a single generated repository (@rules_quarkus) containing:
  - quarkus/defs.bzl: public API macros (quarkus_app, quarkus_test, quarkus_integration_test)
  - deployment/: Maven-locked deployment jars
"""

load("//quarkus/private:versions.bzl", "CORE_DEPLOYMENT_SOURCES_SHA256", "MAVEN_CENTRAL", "SUPPORTED_VERSIONS")

# ---- Version helpers ----

def _extract_minor_version(version):
    """Extracts the minor version (e.g. "3.40") from a full version string."""
    parts = version.split(".")
    if len(parts) < 2:
        fail("Invalid Quarkus version '{}': expected MAJOR.MINOR.PATCH format".format(version))
    return parts[0] + "." + parts[1]

def _validate_version(version):
    """Validates a full Quarkus version against SUPPORTED_VERSIONS.

    The quarkifier is bytecode-coupled to exact patch versions, so the full
    version must match the supported patch for its minor exactly.

    Returns:
        The minor version string (e.g. "3.40").
    """
    minor = _extract_minor_version(version)
    supported_list = ", ".join([SUPPORTED_VERSIONS[m] for m in sorted(SUPPORTED_VERSIONS)])
    expected = SUPPORTED_VERSIONS.get(minor)
    if not expected:
        fail("Unsupported Quarkus minor version '{}' (from version '{}'). Supported versions: {}".format(
            minor,
            version,
            supported_list,
        ))
    if version != expected:
        fail("Unsupported Quarkus version '{}': the quarkifier is coupled to exact patch versions. Supported versions: {}".format(
            version,
            supported_list,
        ))
    return minor

def _sanitize_version(minor_version):
    """Replaces dots with underscores for use in Bazel target and repo names."""
    return minor_version.replace(".", "_")

def _maven_target_name(coordinate_key):
    """Matches rules_jvm_external's versionless target-name escaping."""
    parts = coordinate_key.split(":")

    # rules_jvm_external omits the default `jar` packaging segment when it
    # constructs a classifier target (G:A:jar:C -> G_A_C).
    target_key = ":".join([parts[0], parts[1], parts[3]]) if len(parts) == 4 and parts[2] == "jar" else coordinate_key
    return target_key.replace(".", "_").replace("-", "_").replace(":", "_").replace("$", "_")

def _coordinate_fields(coordinate_key, version):
    """Converts a rules_jvm_external versionless coordinate to GACTV fields."""
    parts = coordinate_key.split(":")
    if len(parts) < 2 or len(parts) > 4:
        fail("Unsupported artifact coordinate '{}' in maven lock file".format(coordinate_key))
    return {
        "artifactId": parts[1],
        "classifier": parts[3] if len(parts) == 4 else "",
        "groupId": parts[0],
        "type": parts[2] if len(parts) >= 3 else "jar",
        "version": version,
    }

def _lock_coordinate_keys(lock_data, dependencies):
    """Returns every resolved coordinate identity present in a v3 lock."""
    coordinate_keys = {}
    for dependency_key, direct_dependencies in dependencies.items():
        coordinate_keys[dependency_key] = True
        if type(direct_dependencies) != "list":
            fail("Invalid dependency list for '{}' in maven lock file".format(dependency_key))
        for coordinate_key in direct_dependencies:
            coordinate_keys[coordinate_key] = True
    packages = lock_data.get("packages", {})
    if type(packages) != "dict":
        fail("Invalid rules_jvm_external v3 lock: 'packages' must be an object")
    for coordinate_key in packages:
        coordinate_keys[coordinate_key] = True
    return coordinate_keys

def _resolved_coordinate_keys(artifact_key, artifact, dependency_coordinate_keys):
    """Returns every concrete lock key represented by an artifact entry.

    rules_jvm_external v3 keys `artifacts` by G:A even when the same artifact
    resolves more than one file (for example default and `runtime` classifier
    JARs). The dependency graph retains the concrete identities, including
    leaf artifacts which appear only as dependency values, so it is
    authoritative whenever it contains matching entries.
    """
    if len(artifact_key.split(":")) > 2:
        prefix = artifact_key + ":"
        concrete_keys = [
            key
            for key in dependency_coordinate_keys
            if key == artifact_key or key.startswith(prefix)
        ]
        return sorted(concrete_keys) if concrete_keys else [artifact_key]

    prefix = artifact_key + ":"
    graph_keys = [
        key
        for key in dependency_coordinate_keys
        if key == artifact_key or key.startswith(prefix)
    ]
    if graph_keys:
        return sorted(graph_keys)

    shasums = artifact.get("shasums", {})
    if type(shasums) != "dict" or len(shasums) != 1:
        fail("Artifact '{}' has ambiguous resolved files but no concrete v3 dependency keys".format(artifact_key))
    file_kind = shasums.keys()[0]
    return [artifact_key if file_kind == "jar" else artifact_key + ":jar:" + file_kind]

def _runtime_catalog(lock_data, target_overrides = {}):
    """Normalizes the graph selected by the authoritative Maven lock."""
    lock_version = str(lock_data.get("version", ""))
    if lock_version != "3":
        fail("Unsupported rules_jvm_external lock version '{}'; application-model fidelity requires v3".format(lock_version))

    artifacts = lock_data.get("artifacts", {})
    dependencies = lock_data.get("dependencies", {})
    if type(artifacts) != "dict" or type(dependencies) != "dict":
        fail("Invalid rules_jvm_external v3 lock: 'artifacts' and 'dependencies' must be objects")
    input_artifacts = lock_data.get("__INPUT_ARTIFACTS_HASH", {})
    if type(input_artifacts) != "dict":
        fail("Invalid rules_jvm_external v3 lock: '__INPUT_ARTIFACTS_HASH' must be an object")
    dependency_coordinate_keys = _lock_coordinate_keys(lock_data, dependencies)

    nodes_by_key = {}
    base_to_resolved = {}
    for artifact_key in sorted(artifacts):
        artifact = artifacts[artifact_key]
        if type(artifact) != "dict" or not artifact.get("version"):
            fail("Invalid artifact entry '{}' in maven lock file".format(artifact_key))
        coordinate_keys = _resolved_coordinate_keys(artifact_key, artifact, dependency_coordinate_keys)
        base_to_resolved[artifact_key] = artifact_key if artifact_key in coordinate_keys else coordinate_keys[0]
        for coordinate_key in coordinate_keys:
            base_to_resolved[coordinate_key] = coordinate_key
            nodes_by_key[coordinate_key] = {
                "coordinateKey": coordinate_key,
                "coordinates": _coordinate_fields(coordinate_key, artifact["version"]),
                "dependencies": [],
                "exclusions": [],
                "optional": False,
                "targetName": target_overrides.get(coordinate_key, _maven_target_name(coordinate_key)),
            }

    nodes = [nodes_by_key[key] for key in sorted(nodes_by_key)]

    unknown_overrides = sorted([key for key in target_overrides if key not in nodes_by_key])
    if unknown_overrides:
        fail("Runtime target overrides are absent from the Maven lock: {}".format(unknown_overrides))
    target_names = [node["targetName"] for node in nodes]
    if len(target_names) != len({name: True for name in target_names}):
        fail("Runtime target overrides must not assign duplicate Bazel target names")

    for node in nodes:
        direct_dependencies = dependencies.get(node["coordinateKey"], [])
        if type(direct_dependencies) != "list":
            fail("Invalid dependency list for '{}' in maven lock file".format(node["coordinateKey"]))
        node["dependencies"] = sorted([base_to_resolved.get(dep, dep) for dep in direct_dependencies])

    conflicts = lock_data.get("conflict_resolution", {})
    if type(conflicts) != "dict":
        fail("Invalid rules_jvm_external v3 lock: 'conflict_resolution' must be an object")
    ordered_conflicts = {key: conflicts[key] for key in sorted(conflicts)}
    direct_artifacts = [
        base_to_resolved[key]
        for key in sorted(input_artifacts)
        # The input signature also contains repositories and BOMs. Neither is
        # a resolved runtime artifact; resolved artifacts always have an entry
        # in the v3 lock's `artifacts` object.
        if key in base_to_resolved
    ]
    return {
        "conflictResolution": ordered_conflicts,
        "directArtifacts": direct_artifacts,
        "nodes": nodes,
        "schemaVersion": "quarkus-bazel-runtime-catalog-v1",
    }

def _platform_bom(coordinate):
    """Parses the public G:A:V platform BOM notation into transport coordinates."""
    parts = coordinate.split(":")
    if len(parts) != 3 or not parts[0] or not parts[1] or not parts[2]:
        fail("Invalid platform BOM '{}': expected groupId:artifactId:version".format(coordinate))
    return {
        "artifactId": parts[1],
        "classifier": "",
        "groupId": parts[0],
        "type": "pom",
        "version": parts[2],
    }

def _write_platform_catalog(rctx):
    """Downloads exact Quarkus platform properties and writes their model catalog."""
    imports = []
    property_files = []
    for coordinate in rctx.attr.platform_boms:
        bom = _platform_bom(coordinate)
        properties_artifact = bom["artifactId"] + "-quarkus-platform-properties"
        relative_path = "{group}/{artifact}/{version}/{artifact}-{version}.properties".format(
            artifact = properties_artifact,
            group = bom["groupId"].replace(".", "/"),
            version = bom["version"],
        )
        repo_path = "model/platform-properties/" + relative_path
        rctx.report_progress("Resolving Quarkus platform properties for " + coordinate)
        rctx.download(
            url = [repository.removesuffix("/") + "/" + relative_path for repository in rctx.attr.artifact_repositories],
            output = repo_path,
        )
        imports.append(bom)
        property_files.append(repo_path)

    catalog = {
        "imports": imports,
        "properties": {key: rctx.attr.platform_properties[key] for key in sorted(rctx.attr.platform_properties)},
        "propertyFiles": property_files,
        "schemaVersion": "quarkus-bazel-platform-catalog-v1",
    }
    rctx.file("model/platform-catalog-v1.json", json.encode(catalog) + "\n")

# Pure helpers exported only for Starlark unit tests. Production consumers use
# the generated catalog file targets, never these implementation functions.
runtime_catalog_for_test = _runtime_catalog
maven_target_name_for_test = _maven_target_name

def _jar_target_name(relative_jar_path):
    """Derives the java_import target name from the Maven-relative jar path.

    Preserves the historical GAV target name for an ordinary jar and appends
    the concrete file suffix for classifiers so variants cannot collide.
    """
    parts = relative_jar_path.split("/")
    if len(parts) < 3:
        base = relative_jar_path.removesuffix(".jar")
    else:
        base = "/".join(parts[:-1])
        artifact_id = parts[-3]
        version = parts[-2]
        file_stem = parts[-1].removesuffix(".jar")
        default_stem = artifact_id + "-" + version
        if file_stem != default_stem:
            suffix = file_stem.removeprefix(default_stem + "-")
            base += "/" + suffix
    return base.replace("/", "_").replace(".", "_").replace("-", "_")

jar_target_name_for_test = _jar_target_name

def _write_jar_build(rctx, subdir, all_jars, core_jar_set = None, extra_artifacts = []):
    """Downloads resolved jars into subdir/ and writes a BUILD file with java_import targets.

    Args:
        rctx: Repository context.
        subdir: Destination subdirectory (e.g. "deployment", "conditional").
        all_jars: Iterable of _locked_artifact structs for JARs to materialize.
        core_jar_set: Optional dict of relative_paths that form the "core" subset.
            When provided an extra java_library(name = "core") is emitted.
        extra_artifacts: Non-JAR _locked_artifact structs to download and expose through
            the generated artifacts filegroup.

    Returns:
        Dict mapping artifact relative_path → repo-relative path.
    """
    imports = []
    all_targets = []
    core_targets = []
    downloads = []
    repo_paths = {}
    seen = {}
    indexing_patch = None
    indexing_targets = []
    for artifact in all_jars:
        relative_jar_path = artifact.relative_path
        target_name = _jar_target_name(relative_jar_path)
        jar_repo_path = "jars/" + relative_jar_path

        if target_name in seen:
            seen[target_name] += 1
            n = seen[target_name]

            # buildifier: disable=print
            print(("WARNING: rules_quarkus: {} jars collide on target name '{}' " +
                   "({}); keeping both, this one as '{}_dup{}'.").format(
                subdir,
                target_name,
                relative_jar_path,
                target_name,
                n,
            ))
            target_name = "{}_dup{}".format(target_name, n)
            jar_repo_path = "jars/dup{}/{}".format(n, relative_jar_path)
        else:
            seen[target_name] = 1

        dest_path = subdir + "/" + jar_repo_path
        downloads.append(struct(output = dest_path, sha256 = artifact.sha256, url = artifact.url))
        if subdir == "deployment" and relative_jar_path.startswith("io/quarkus/quarkus-core-deployment/"):
            indexing_patch = struct(name = target_name, jar = jar_repo_path, path = relative_jar_path)
            repo_paths[relative_jar_path] = subdir + "/jars/patched/" + relative_jar_path
            imports.append('java_import(name = "{n}_unpatched", jars = ["{j}"])'.format(n = target_name, j = jar_repo_path))
        else:
            repo_paths[relative_jar_path] = dest_path
            imports.append(
                'java_import(name = "{n}", jars = ["{j}"], visibility = ["//visibility:public"])'.format(n = target_name, j = jar_repo_path),
            )
        all_targets.append('":{}"'.format(target_name))
        if "/".join(relative_jar_path.split("/")[:-2]) in [
            "io/quarkus/quarkus-core-deployment",
            "io/quarkus/quarkus-core",
            "io/quarkus/quarkus-builder",
            "io/quarkus/quarkus-bootstrap-app-model",
            "io/quarkus/quarkus-bootstrap-core",
            "io/quarkus/quarkus-fs-util",
            "io/smallrye/jandex",
            "io/smallrye/config/smallrye-config-core",
            "io/smallrye/config/smallrye-config-common",
            "org/jboss/logging/jboss-logging",
        ]:
            indexing_targets.append('":{}"'.format(target_name))
        if core_jar_set and relative_jar_path in core_jar_set:
            core_targets.append('":{}"'.format(target_name))

    artifact_files = []
    seen_artifact_paths = {}
    for artifact in extra_artifacts:
        relative_path = artifact.relative_path
        repo_path = "artifacts/" + relative_path
        if relative_path in seen_artifact_paths:
            seen_artifact_paths[relative_path] += 1
            n = seen_artifact_paths[relative_path]

            # buildifier: disable=print
            print(("WARNING: rules_quarkus: {} artifacts collide on repository path '{}' " +
                   "({}); keeping both, this one under 'dup{}'.").format(
                subdir,
                relative_path,
                relative_path,
                n,
            ))
            repo_path = "artifacts/dup{}/{}".format(n, relative_path)
        else:
            seen_artifact_paths[relative_path] = 1
        dest_path = subdir + "/" + repo_path
        downloads.append(struct(output = dest_path, sha256 = artifact.sha256, url = artifact.url))
        repo_paths[relative_path] = dest_path
        artifact_files.append('":{}"'.format(repo_path))

    _download_locked_artifacts(rctx, downloads)

    if indexing_patch != None:
        _prepare_directory_indexing_patch(rctx)
        compile_deps = [
            target.replace(indexing_patch.name + '"', indexing_patch.name + '_unpatched"')
            for target in indexing_targets
        ]
        imports.extend([
            'java_library(name = "directory_indexing_classes", srcs = ["indexing/io/quarkus/deployment/index/ApplicationArchiveBuildStep.java"], deps = [{}])'.format(", ".join(compile_deps)),
            'java_single_jar(name = "directory_indexing_jar", deps = [":libdirectory_indexing_classes.jar", "{j}"], output = "jars/patched/{p}")'.format(j = indexing_patch.jar, p = indexing_patch.path),
            'java_import(name = "{n}", jars = [":directory_indexing_jar"])'.format(n = indexing_patch.name),
            'java_test(name = "directory_indexing_test", srcs = ["@com_clementguillot_rules_quarkus//quarkus/patches:DirectoryIndexTest.java"], main_class = "org.junit.platform.console.ConsoleLauncher", use_testrunner = False, jvm_flags = ["-Djava.util.logging.manager=org.jboss.logmanager.LogManager"], args = ["execute", "--select-class=io.quarkus.deployment.index.DirectoryIndexTest", "--fail-if-no-tests"], deps = [{deps}, "@com_clementguillot_rules_quarkus//quarkus/patches:junit_{minor}"])'.format(deps = ", ".join(indexing_targets), minor = _sanitize_version(_extract_minor_version(rctx.attr.quarkus_version))),
        ])

    libraries = [
        'java_library(name = "all", exports = [{}])'.format(", ".join(all_targets)),
        'filegroup(name = "artifacts", srcs = [{}])'.format(", ".join(artifact_files)),
    ]
    if core_jar_set != None:
        libraries.insert(0, 'java_library(name = "core", exports = [{}])'.format(", ".join(core_targets)))

    rctx.file(subdir + "/BUILD.bazel", content = """\
load("@rules_java//java:java_import.bzl", "java_import")
load("@rules_java//java:java_library.bzl", "java_library")
load("@rules_java//java:java_single_jar.bzl", "java_single_jar")
load("@rules_java//java:java_test.bzl", "java_test")
package(default_visibility = ["//visibility:public"])
{imports}
{libraries}
""".format(
        imports = "\n".join(imports),
        libraries = "\n".join(libraries),
    ))
    return repo_paths

def _prepare_directory_indexing_patch(rctx):
    """Compiles the approved Quarkus directory-index fix from pinned upstream sources."""
    version = rctx.attr.quarkus_version
    source_path = "io/quarkus/quarkus-core-deployment/{v}/quarkus-core-deployment-{v}-sources.jar".format(v = version)
    rctx.download_and_extract(
        url = [repository.removesuffix("/") + "/" + source_path for repository in rctx.attr.artifact_repositories],
        sha256 = CORE_DEPLOYMENT_SOURCES_SHA256[version],
        type = "zip",
        output = "deployment/indexing",
    )
    rctx.patch(rctx.attr._directory_indexes_patch, strip = 1)

def _write_deployment_build(rctx, all_jars, core_jar_set, extra_artifacts = []):
    """Copies resolved jars into deployment/ and writes its BUILD file."""
    return _write_jar_build(rctx, "deployment", all_jars, core_jar_set, extra_artifacts)

def _write_conditional_build(rctx, all_jars):
    """Materializes conditional candidates without placing them on the public runtime graph."""
    return _write_jar_build(rctx, "conditional", all_jars)

def _write_test_jvm_entry_point_build(rctx):
    """Builds the test JVM's entry point: a JUnit Platform launcher session running a test's classes."""
    rctx.file("testing/BUILD.bazel", content = """\
load("@rules_java//java:java_library.bzl", "java_library")
load("@rules_java//java:java_single_jar.bzl", "java_single_jar")
load("@rules_java//java:java_import.bzl", "java_import")
package(default_visibility = ["//visibility:public"])
java_import(
    name = "worker_support",
    testonly = True,
    jars = ["@com_clementguillot_rules_quarkus//quarkus/testing/runtime:worker_support"],
)
# The runtime's JVM runs the worker beside the core deployment closure, which provides these
# Quarkus APIs; the worker jar must not carry a second copy of them.
java_library(
    name = "quarkus_test_mode_api",
    neverlink = True,
    exports = ["//deployment:core"],
)
java_library(
    name = "guest_test_worker_classes",
    testonly = True,
    srcs = [
        "@com_clementguillot_rules_quarkus//quarkus/testing/runtime:GuestTestWorker.java",
        "@com_clementguillot_rules_quarkus//quarkus/testing/runtime:JUnitXmlTestReport.java",
        "@com_clementguillot_rules_quarkus//quarkus/testing/runtime:QuarkusTestModeRuntime.java",
        "@com_clementguillot_rules_quarkus//quarkus/testing/runtime:TestModeRuntimeWorker.java",
        "@com_clementguillot_rules_quarkus//quarkifier:src/main/java/com/clementguillot/quarkifier/file/VirtualThreadFileOperations.java",
    ],
    # VirtualThreadFileOperations uses StructuredTaskScope, a preview API in Java 25; the runtime's
    # JVM and the launcher's worker JVMs enable preview features.
    javacopts = ["--enable-preview"],
    deps = [
        ":quarkus_test_mode_api",
        ":worker_support",
    ],
)
java_single_jar(
    name = "guest_test_worker",
    testonly = True,
    deps = [":guest_test_worker_classes"],
)
# The test JVM runs the entry point on the test's class path, which provides the JUnit Platform
# launcher and reporting and JUnit Jupiter (the test infrastructure); the entry point's jar must
# not carry a second copy of them.
java_library(
    name = "test_jvm_api",
    neverlink = True,
    exports = [
        "@maven//:org_junit_jupiter_junit_jupiter_api",
        "@maven//:org_junit_platform_junit_platform_console_standalone",
        "@maven//:org_junit_platform_junit_platform_launcher",
    ],
)
java_library(
    name = "test_jvm_entry_point_classes",
    testonly = True,
    srcs = ["@com_clementguillot_rules_quarkus//quarkus/testing/runtime:test_jvm_entry_point_sources"],
    deps = [":test_jvm_api"],
)
java_single_jar(
    name = "test_jvm_entry_point",
    testonly = True,
    deps = [":test_jvm_entry_point_classes"],
)
""")

# ---- Generated @rules_quarkus//quarkus:defs.bzl ----

_DEFS_BZL_TEMPLATE = """\
\"\"\"Public API — load Quarkus application, test, and extension macros from here.

    load(
        "@rules_quarkus//quarkus:defs.bzl",
        "quarkus_app",
        "quarkus_codegen",
        "quarkus_extension_runtime",
        "quarkus_integration_test",
        "quarkus_java_library",
        "quarkus_test",
    )

quarkus_app() automatically creates a <name>_dev target for Quarkus dev mode
with hot-reload support. Use dev=False to opt out.
Use native=True to create a <name>_native target for GraalVM native image compilation.

quarkus_extension_runtime() wraps a local Quarkus extension runtime module;
depend on that runtime target from application code and the deployment side is
added to Quarkus augmentation automatically.
\"\"\"
load("@com_clementguillot_rules_quarkus//quarkus/private:quarkus_app_impl.bzl", "quarkus_app_rule")
load("@com_clementguillot_rules_quarkus//quarkus/private:quarkus_codegen_impl.bzl", "quarkus_codegen_root_rule", "quarkus_codegen_rule")
load("@com_clementguillot_rules_quarkus//quarkus/private:quarkus_dev_impl.bzl", "quarkus_dev_rule")
load("@com_clementguillot_rules_quarkus//quarkus/private:quarkus_dev_services.bzl", _quarkus_dev_services = "quarkus_dev_services")
load("@com_clementguillot_rules_quarkus//quarkus/private:quarkus_extension_impl.bzl", "quarkus_extension_runtime_rule")
load("@com_clementguillot_rules_quarkus//quarkus/private:quarkus_native_app_impl.bzl", "quarkus_native_app_rule")
load("@com_clementguillot_rules_quarkus//quarkus/private:quarkus_native_container_app_impl.bzl", "quarkus_native_container_app_rule")
load("@com_clementguillot_rules_quarkus//quarkus/private:quarkus_test_impl.bzl", _quarkus_integration_test = "quarkus_integration_test", _quarkus_test = "quarkus_test", _quarkus_test_classes_directory = "quarkus_test_classes_directory", _quarkus_test_model = "quarkus_test_model")
load("@com_clementguillot_rules_quarkus//quarkus/private:versions.bzl", "DEFAULT_NATIVE_BUILDER_IMAGE")
load("@rules_java//java:java_library.bzl", "java_library")

_QUARKUS_VERSION = "{version}"
_QUARKIFIER_TOOL = "@com_clementguillot_rules_quarkus//quarkifier:quarkifier_{minor}_deploy.jar"
_DEPLOYMENT_DEPS = "@rules_quarkus//deployment:all"
_DEPLOYMENT_ARTIFACTS = "@rules_quarkus//deployment:artifacts"
_CORE_DEPLOYMENT_DEPS = "@rules_quarkus//deployment:core"
_CONDITIONAL_DEPS = "@rules_quarkus//conditional:all"
_CONDITIONAL_CATALOG = "@rules_quarkus//model:conditional-catalog-v1.json"
_DEPLOYMENT_CATALOG = "@rules_quarkus//model:deployment-catalog-v1.json"
_RUNTIME_CATALOG = "@rules_quarkus//model:runtime-catalog-v1.json"
_PLATFORM_CATALOG = "@rules_quarkus//model:platform-catalog-v1.json"
_PLATFORM_PROPERTIES = "@rules_quarkus//model:platform_properties"
_TEST_INFRASTRUCTURE_DEPS = [
    "@maven//:org_hamcrest_hamcrest",
    "@maven//:org_junit_jupiter_junit_jupiter",
    "@maven//:org_junit_jupiter_junit_jupiter_api",
    "@maven//:org_junit_platform_junit_platform_console_standalone",
    "@maven//:org_junit_platform_junit_platform_launcher",
]

# Digest-pinned so the native-image toolchain is part of the action key
# (a mutable tag lets the same cache key cover different GraalVM versions).
_DEFAULT_BUILDER_IMAGE = DEFAULT_NATIVE_BUILDER_IMAGE

# The container services an application's tests and dev mode run beside (`dev_services`): the
# images they start and the Compose project the tests start before their JVM.
quarkus_dev_services = _quarkus_dev_services

# One class directory of a suite's test libraries, the test classes directory of each of its
# quarkus_test targets (`test_classes_directory`).
quarkus_test_classes_directory = _quarkus_test_classes_directory

def _declare_quarkus_codegen(name, srcs, deps, exports, runtime_deps, resources, source_roots, mode,
                             build_properties, resource_strip_prefix, application_name,
                             target_kwargs):
    if mode not in ("main", "test"):
        fail("quarkus_codegen mode must be 'main' or 'test', got '{{}}'".format(mode))
    roots = source_roots
    if roots == None:
        roots = ["src/test"] if mode == "test" else ["src/main"]
    target_kwargs = dict(target_kwargs)
    if "testonly" not in target_kwargs:
        target_kwargs["testonly"] = mode == "test"

    # Common attributes that must govern the hidden targets exactly as they
    # govern the library: otherwise `bazel build //...` still runs the
    # generation action on a platform the author excluded, or on a target they
    # marked manual.
    root_kwargs = {{
        key: target_kwargs[key]
        for key in ("exec_compatible_with", "exec_properties", "tags", "target_compatible_with", "testonly")
        if key in target_kwargs
    }}

    root_name = name + "_application_root"
    quarkus_codegen_root_rule(
        name = root_name,
        srcs = srcs,
        resources = resources,
        resource_strip_prefix = resource_strip_prefix,
        deps = deps,
        exports = exports,
        runtime_deps = runtime_deps,
        **root_kwargs
    )
    quarkus_codegen_rule(
        name = name,
        application_name = application_name,
        build_properties = build_properties,
        conditional_deps = _CONDITIONAL_DEPS,
        conditional_catalog = _CONDITIONAL_CATALOG,
        deployment_catalog = _DEPLOYMENT_CATALOG,
        deployment_artifacts = _DEPLOYMENT_ARTIFACTS,
        deployment_deps = _DEPLOYMENT_DEPS,
        deps = [":" + root_name],
        mode = mode,
        platform_catalog = _PLATFORM_CATALOG,
        platform_properties = _PLATFORM_PROPERTIES,
        quarkifier_tool = _QUARKIFIER_TOOL,
        quarkus_version = _QUARKUS_VERSION,
        resources = resources,
        runtime_catalog = _RUNTIME_CATALOG,
        source_roots = roots,
        srcs = srcs,
        **target_kwargs
    )

def quarkus_codegen(name, srcs, deps, resources = [], source_roots = None, mode = "main",
                    build_properties = {{}}, resource_strip_prefix = "", exports = [],
                    runtime_deps = [], **kwargs):
    \"\"\"Runs extension-provided Quarkus code generators and emits a Java source jar.

    The generated target can be listed directly in java_library.srcs.
    \"\"\"
    _declare_quarkus_codegen(
        name = name,
        application_name = name,
        build_properties = build_properties,
        deps = deps,
        exports = exports,
        mode = mode,
        resource_strip_prefix = resource_strip_prefix,
        resources = resources,
        source_roots = source_roots,
        srcs = srcs,
        runtime_deps = runtime_deps,
        target_kwargs = kwargs,
    )

def quarkus_java_library(name, srcs = [], resources = [], deps = [], codegen_srcs = None,
                         codegen_source_roots = None, codegen_mode = "main",
                         codegen_build_properties = {{}}, resource_strip_prefix = "",
                         exports = [], runtime_deps = [], codegen = False, **kwargs):
    \"\"\"Creates a java_library with optional Quarkus-generated Java sources.\"\"\"

    # java_library rejects `deps` without `srcs` ("deps not allowed without
    # srcs; move to runtime_deps?") instead of silently dropping them. An
    # explicitly empty codegen_srcs is the same class of mistake: it is what a
    # glob produces once its directory is renamed, and Bazel 7 still defaults
    # glob() to allow_empty = True. Without this the target would quietly
    # downgrade to a plain java_library and fail much later, in compilation of
    # the handwritten sources that expected generated types.
    if codegen_srcs != None and not codegen_srcs and not codegen:
        fail("codegen_srcs is empty; use codegen = True for dependency-only generation?")
    codegen_srcs = codegen_srcs or []
    all_srcs = list(srcs)
    java_kwargs = dict(kwargs)
    has_codegen = codegen or bool(codegen_srcs)
    if has_codegen and codegen_mode == "test" and "testonly" not in java_kwargs:
        java_kwargs["testonly"] = True
    if resource_strip_prefix:
        java_kwargs["resource_strip_prefix"] = resource_strip_prefix
    if has_codegen:
        codegen_name = name + "_quarkus_codegen"
        codegen_kwargs = {{"testonly": java_kwargs.get("testonly", False)}}
        for attribute in ("exec_compatible_with", "exec_properties", "tags", "target_compatible_with"):
            if attribute in java_kwargs:
                codegen_kwargs[attribute] = java_kwargs[attribute]
        _declare_quarkus_codegen(
            name = codegen_name,
            # The model's application artifact must name the library being
            # built, not the generated helper target.
            application_name = name,
            build_properties = codegen_build_properties,
            deps = deps,
            exports = exports,
            mode = codegen_mode,
            resource_strip_prefix = resource_strip_prefix,
            resources = resources,
            source_roots = codegen_source_roots,
            srcs = codegen_srcs,
            runtime_deps = runtime_deps,
            target_kwargs = codegen_kwargs,
        )
        all_srcs.append(":" + codegen_name)
    java_library(
        name = name,
        srcs = all_srcs,
        resources = resources,
        deps = deps,
        exports = exports,
        runtime_deps = runtime_deps,
        **java_kwargs
    )

def quarkus_app(name, dev = True, dev_build_args = [], dev_deps = None, dev_project_files = {{}}, dev_services = None, dev_watch_dirs = [], continuous_tests = [], native = False, native_container_build = False,
                native_container_runtime = "auto", native_builder_image = _DEFAULT_BUILDER_IMAGE,
                package_type = "fast-jar", build_properties = {{}}, **kwargs):
    \"\"\"Builds a Quarkus application with optional dev-mode and native targets.

    Creates:
      - <name>: production JVM package (bazel run //pkg:<name>)
      - <name>_dev: dev mode with hot-reload (bazel run //pkg:<name>_dev), unless dev=False
      - <name>_native: native binary (bazel run //pkg:<name>_native), if native=True or native_container_build=True

    Args:
        name: Target name.
        dev: If True (default), also creates a <name>_dev target for dev mode.
        dev_build_args: Extra flags for the hot-reload `bazel build` (e.g. ["--config=dev"]).
            Must match the flags you pass to `bazel run` for the dev target, otherwise
            rebuilt classes land in a different output tree and hot-reload syncs stale files.
        dev_deps: The dev target's deps, where the dev loop wants a different artifact from
            the one the application packages (e.g. a frontend resource library holding only the
            HTML shell, its bundle served from `dev_project_files`). Defaults to `deps`. The
            dev target builds in the caller's configuration, so this, not a `select`, is what
            tells the two apart.
        dev_project_files: Built files the application reads from its project directory
            rather than its classpath, keyed by target and valued by the workspace-relative
            directory the outputs are mirrored into for the dev session
            (e.g. {{"//web/js:main_dev": "web/jvm/web/scalajs"}}). The session owns each
            directory and deletes whatever else it holds. The outputs are built in the dev
            configuration, rebuilt with the dev target on every hot-reload rebuild, and
            mirrored after it, a changed file rewritten in place.
        dev_services: The quarkus_dev_services the dev target runs beside: its launcher exports
            their images' variables, which the application's Dev Services start.
        dev_watch_dirs: Workspace-relative directories the hot-reload watcher observes beyond
            the source roots derived from `deps` (e.g. ["web/js/src/main/scala"]). Sources that
            reach the application as a built asset rather than as a classpath entry have no
            dependency edge to derive a source root from, so name them here.
        continuous_tests: quarkus_test targets of the application that the dev target runs as
            Quarkus's continuous testing does, inside its own JVM, from the build it runs (press
            `r` in the dev console, or set `quarkus.test.continuous-testing=enabled`). Their
            environment, data, JVM flags and test-augmentation properties become the dev
            process's, so they must agree. The dev target is then `testonly`.
        native: If True, creates a <name>_native target using rules_graalvm (host compilation).
        native_container_build: If True, creates a <name>_native target using Docker/Podman (container compilation).
        native_container_runtime: Container runtime: 'auto' (default), 'docker', or 'podman'.
        native_builder_image: Builder image for container native compilation.
        package_type: JVM output: fast-jar, uber-jar, mutable-jar, legacy-jar, or aot-jar.
        build_properties: Declared build-time properties shared by the JVM, dev, and native targets.
        **kwargs: Passed to the underlying quarkus_app_rule (deps, version, jvm_flags, etc.).
    \"\"\"
    if continuous_tests and not dev:
        fail("continuous_tests run in the dev target, which dev = False leaves out")
    if native and native_container_build:
        fail("Cannot set both 'native' and 'native_container_build'. " +
             "Use 'native' for host-based compilation (rules_graalvm) or " +
             "'native_container_build' for container-based compilation (Docker/Podman).")

    quarkus_app_rule(
        name = name,
        build_properties = build_properties,
        package_type = package_type,
        quarkus_version = _QUARKUS_VERSION,
        quarkifier_tool = _QUARKIFIER_TOOL,
        deployment_deps = _DEPLOYMENT_DEPS,
        deployment_artifacts = _DEPLOYMENT_ARTIFACTS,
        conditional_deps = _CONDITIONAL_DEPS,
        conditional_catalog = _CONDITIONAL_CATALOG,
        deployment_catalog = _DEPLOYMENT_CATALOG,
        platform_catalog = _PLATFORM_CATALOG,
        platform_properties = _PLATFORM_PROPERTIES,
        runtime_catalog = _RUNTIME_CATALOG,
        **kwargs
    )

    # Attrs shared by the secondary (_dev / _native) targets.
    main_class = kwargs.get("main_class", "")
    common = dict(
        build_properties = build_properties,
        main_class = main_class,
        quarkus_version = _QUARKUS_VERSION,
        quarkifier_tool = _QUARKIFIER_TOOL,
        deployment_deps = _DEPLOYMENT_DEPS,
        conditional_deps = _CONDITIONAL_DEPS,
        conditional_catalog = _CONDITIONAL_CATALOG,
        deployment_catalog = _DEPLOYMENT_CATALOG,
        deployment_artifacts = _DEPLOYMENT_ARTIFACTS,
        deps = kwargs.get("deps", []),
        platform_catalog = _PLATFORM_CATALOG,
        platform_properties = _PLATFORM_PROPERTIES,
        runtime_catalog = _RUNTIME_CATALOG,
        version = kwargs.get("version", ""),
    )
    if dev:
        dev_common = dict(common)
        if dev_deps != None:
            dev_common["deps"] = dev_deps
        if continuous_tests:
            # The tests are testonly, and so is what depends on them.
            dev_common["testonly"] = True
        quarkus_dev_rule(
            name = name + "_dev",
            continuous_tests = continuous_tests,
            core_deployment_deps = _CORE_DEPLOYMENT_DEPS,
            dev_build_args = dev_build_args,
            dev_project_files = dev_project_files,
            dev_services = dev_services,
            dev_watch_dirs = dev_watch_dirs,
            **dev_common
        )
    if native:
        quarkus_native_app_rule(
            name = name + "_native",
            **common
        )
    if native_container_build:
        quarkus_native_container_app_rule(
            name = name + "_native",
            container_runtime = native_container_runtime,
            builder_image = native_builder_image,
            native_arch = select({{
                "@platforms//cpu:aarch64": "aarch64",
                "@platforms//cpu:x86_64": "amd64",
                "//conditions:default": "unsupported",
            }}),
            **common
        )

def _prepare_test_target(name, srcs, deps, test_packages, test_classes, jvm_flags, build_properties, kwargs):
    test_deps = deps or []
    if srcs:
        compile_deps = []
        seen_compile_deps = {{}}
        for dep in test_deps + _TEST_INFRASTRUCTURE_DEPS:
            if dep not in seen_compile_deps:
                seen_compile_deps[dep] = True
                compile_deps.append(dep)
        java_library(
            name = name + "_lib",
            srcs = srcs,
            deps = compile_deps,
            testonly = True,
        )
        test_deps = [":" + name + "_lib"]

    test_kwargs = {{}}
    if test_packages:
        test_kwargs["test_packages"] = test_packages
    if test_classes:
        test_kwargs["test_classes"] = test_classes
    if jvm_flags:
        test_kwargs["jvm_flags"] = jvm_flags
    if build_properties != None:
        test_kwargs["build_properties"] = build_properties
    test_kwargs.update(kwargs)

    return struct(
        deps = test_deps,
        kwargs = test_kwargs,
    )

def quarkus_test(name, srcs = None, deps = None, test_packages = None, test_classes = None,
                 jvm_flags = None, build_properties = None, **kwargs):
    \"\"\"Runs @QuarkusTest-annotated JUnit 5 tests with full Quarkus augmentation.

    If srcs is provided, a java_library is created internally to compile the
    test sources. If srcs is omitted, deps must include a pre-compiled
    java_library containing the test classes.
    \"\"\"
    prepared = _prepare_test_target(
        name,
        srcs,
        deps,
        test_packages,
        test_classes,
        jvm_flags,
        build_properties,
        kwargs,
    )

    prepared.kwargs["test_jvm_entry_point"] = "@rules_quarkus//testing:test_jvm_entry_point"
    prepared.kwargs["guest_test_worker"] = "@rules_quarkus//testing:guest_test_worker"
    prepared.kwargs["core_deployment_deps"] = _CORE_DEPLOYMENT_DEPS
    prepared.kwargs.setdefault("reuse_runtime", False)
    execution_properties = dict(prepared.kwargs.get("exec_properties", {{}}))
    # The test runs the Dev Services' containers on a Docker daemon of its own: a Firecracker VM,
    # as root.
    execution_properties.setdefault("test.workload-isolation-type", "firecracker")
    execution_properties.setdefault("test.EstimatedFreeDiskBytes", "20GB")
    execution_properties["test.enable-vfs"] = "false"
    if prepared.kwargs["reuse_runtime"]:
        execution_properties.setdefault("test.recycle-runner", "true")
        execution_properties.setdefault("test.allow-remote-snapshots", "true")
        execution_properties.setdefault("test.preserve-workspace", "true")
        execution_properties.setdefault("test.remote-snapshot-save-policy", "always")
        execution_properties.setdefault("test.snapshot-read-policy", "newest")
        execution_properties.setdefault("test.runner-recycling-max-wait", "5s")
        execution_properties["model_assembly.preserve-workspace"] = "true"
        execution_properties["model_assembly.clean-workspace-inputs"] = "*"
        execution_properties["model_assembly.enable-vfs"] = "false"
    prepared.kwargs["exec_properties"] = execution_properties
    _quarkus_test(
        name = name,
        quarkus_version = _QUARKUS_VERSION,
        quarkifier_tool = _QUARKIFIER_TOOL,
        deployment_deps = _DEPLOYMENT_DEPS,
        conditional_deps = _CONDITIONAL_DEPS,
        conditional_catalog = _CONDITIONAL_CATALOG,
        deployment_catalog = _DEPLOYMENT_CATALOG,
        deployment_artifacts = _DEPLOYMENT_ARTIFACTS,
        deps = prepared.deps,
        model_private_deps = _TEST_INFRASTRUCTURE_DEPS,
        platform_catalog = _PLATFORM_CATALOG,
        platform_properties = _PLATFORM_PROPERTIES,
        runtime_catalog = _RUNTIME_CATALOG,
        **prepared.kwargs
    )

def quarkus_test_model(name, deps, test_application = None, reuse_runtime = False, exec_properties = None, **kwargs):
    \"\"\"Assembles once the TEST model that a suite's quarkus_test targets share.

    Each quarkus_test of the same deps and test_application names it as its `test_model`, and
    assembles no model of its own: it plans only its own session.

    Args:
        name: The model target.
        deps: The suite's quarkus_test deps, in the same order.
        test_application: The suite's application under test.
        reuse_runtime: Whether the suite's tests keep a resident runtime: the model then carries
            the runtime files they share.
        exec_properties: Where the remote executor runs the assembly.
        **kwargs: Common rule attributes, such as `testonly` and `visibility`.
    \"\"\"
    execution_properties = dict(exec_properties or {{}})
    if reuse_runtime:
        execution_properties["model_assembly.preserve-workspace"] = "true"
        execution_properties["model_assembly.clean-workspace-inputs"] = "*"
        execution_properties["model_assembly.enable-vfs"] = "false"
    _quarkus_test_model(
        name = name,
        quarkus_version = _QUARKUS_VERSION,
        quarkifier_tool = _QUARKIFIER_TOOL,
        deployment_deps = _DEPLOYMENT_DEPS,
        conditional_deps = _CONDITIONAL_DEPS,
        conditional_catalog = _CONDITIONAL_CATALOG,
        deployment_catalog = _DEPLOYMENT_CATALOG,
        deployment_artifacts = _DEPLOYMENT_ARTIFACTS,
        deps = deps,
        model_private_deps = _TEST_INFRASTRUCTURE_DEPS,
        platform_catalog = _PLATFORM_CATALOG,
        platform_properties = _PLATFORM_PROPERTIES,
        runtime_catalog = _RUNTIME_CATALOG,
        test_application = test_application,
        reuse_runtime = reuse_runtime,
        guest_test_worker = "@rules_quarkus//testing:guest_test_worker",
        core_deployment_deps = _CORE_DEPLOYMENT_DEPS,
        exec_properties = execution_properties,
        **kwargs
    )

def quarkus_integration_test(name, app, srcs = None, deps = None, test_packages = None,
                             test_classes = None, jvm_flags = None, **kwargs):
    \"\"\"Runs @QuarkusIntegrationTest tests against a packaged application.

    The app must be a quarkus_app target or its <name>_native target. Test deps
    must include the application library directly or transitively so Quarkus
    can construct the TEST-mode ApplicationModel used by test resources and
    Dev Services.

    If srcs is provided, a java_library is created internally to compile the
    test sources. If srcs is omitted, deps must include a pre-compiled
    java_library containing the integration-test classes.
    \"\"\"
    if "build_properties" in kwargs:
        fail("quarkus_integration_test does not accept build_properties; declare build-time configuration on its app target")

    prepared = _prepare_test_target(
        name,
        srcs,
        deps,
        test_packages,
        test_classes,
        jvm_flags,
        None,
        kwargs,
    )

    _quarkus_integration_test(
        name = name,
        app = app,
        quarkus_version = _QUARKUS_VERSION,
        quarkifier_tool = _QUARKIFIER_TOOL,
        deployment_deps = _DEPLOYMENT_DEPS,
        conditional_deps = _CONDITIONAL_DEPS,
        conditional_catalog = _CONDITIONAL_CATALOG,
        deployment_catalog = _DEPLOYMENT_CATALOG,
        deployment_artifacts = _DEPLOYMENT_ARTIFACTS,
        deps = prepared.deps,
        model_private_deps = _TEST_INFRASTRUCTURE_DEPS,
        platform_catalog = _PLATFORM_CATALOG,
        platform_properties = _PLATFORM_PROPERTIES,
        runtime_catalog = _RUNTIME_CATALOG,
        **prepared.kwargs
    )

def quarkus_extension_runtime(name, group_id, version, runtime_target, deployment_target,
                              artifact_id):
    \"\"\"Builds a Quarkus extension runtime target from java_library targets.

    Mirrors the Maven/Gradle extension layout: a runtime module that application
    code depends on, and a deployment module that runs at augmentation time.
    Bundles a generated META-INF/quarkus-extension.properties into the runtime jar;
    the runtime module's own META-INF/quarkus-extension.yaml resource (read by the
    Dev UI) is carried through, enriched with the Quarkus core version and the
    extension's extension-dependencies (discovered from the compile classpath).

    Creates:
      - <name>: the runtime library. Add it to your application's java_library deps;
        the deployment side is wired into augmentation automatically.

    Args:
        name: Runtime library target name (the extension's public name).
        group_id: Maven groupId for the generated deployment-artifact descriptor.
        version: Maven version for the generated deployment-artifact descriptor.
        runtime_target: java_library target for the runtime module.
        deployment_target: java_library target for the deployment module.
        artifact_id: Extension artifactId (deployment artifact is artifact_id + "-deployment").
    \"\"\"
    quarkus_extension_runtime_rule(
        name = name,
        runtime = runtime_target,
        deployment = deployment_target,
        group_id = group_id,
        artifact_id = artifact_id,
        version = version,
        quarkus_version = _QUARKUS_VERSION,
        quarkifier_tool = _QUARKIFIER_TOOL,
    )
"""

# ---- Lock-driven Maven repository materialization ----

def _canonical_coordinate(fields):
    """Returns Quarkus G:A[:C:T]:V notation for catalog coordinates."""
    group_id = fields["groupId"]
    artifact_id = fields["artifactId"]
    classifier = fields.get("classifier", "")
    artifact_type = fields.get("type", "jar")
    version = fields["version"]
    if not classifier and artifact_type == "jar":
        return "{}:{}:{}".format(group_id, artifact_id, version)
    if not classifier:
        return "{}:{}:{}:{}".format(group_id, artifact_id, artifact_type, version)
    return "{}:{}:{}:{}:{}".format(group_id, artifact_id, classifier, artifact_type, version)

def _normalize_coordinate(coordinate):
    """Normalizes descriptor coordinates to Quarkus G:A[:C:T]:V notation."""
    parts = coordinate.strip().split(":")
    if len(parts) == 3 and all(parts):
        return coordinate.strip()
    if len(parts) == 4 and all(parts):
        if parts[2] == "jar":
            return "{}:{}:{}".format(parts[0], parts[1], parts[3])
        return coordinate.strip()
    if len(parts) == 5 and parts[0] and parts[1] and parts[3] and parts[4]:
        if not parts[2] and parts[3] == "jar":
            return "{}:{}:{}".format(parts[0], parts[1], parts[4])
        if not parts[2]:
            return "{}:{}:{}:{}".format(parts[0], parts[1], parts[3], parts[4])
        return coordinate.strip()
    fail("Invalid Maven coordinate '{}': expected G:A:V, G:A:T:V, or G:A:C:T:V".format(coordinate))

def _property_lines(content):
    """Joins Java-properties continuation lines used by Quarkus descriptors."""
    logical = []
    pending = ""
    for physical in content.split("\n"):
        line = physical.rstrip("\r")
        slash_count = 0
        for char in reversed(line.elems()):
            if char != "\\":
                break
            slash_count += 1
        continued = slash_count % 2 == 1
        if continued:
            line = line[:-1]
        pending += line.lstrip() if pending else line
        if not continued:
            logical.append(pending)
            pending = ""
    if pending:
        logical.append(pending)
    return logical

def _properties(content):
    """Parses the descriptor properties needed by rules_quarkus."""
    result = {}
    for raw_line in _property_lines(content):
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith("!"):
            continue
        separator = -1
        escaped = False
        for index in range(len(line)):
            char = line[index]
            if escaped:
                escaped = False
            elif char == "\\":
                escaped = True
            elif char in ["=", ":", " ", "\t"]:
                separator = index
                break
        if separator < 0:
            key = line
            value = ""
        else:
            key = line[:separator]
            value = line[separator:]
            value = value.lstrip("=: \t")
        result[key.replace("\\:", ":").replace("\\=", "=")] = value.replace("\\:", ":").replace("\\=", "=")
    return result

def _words(value):
    return [word for word in value.replace("\t", " ").split(" ") if word]

def _host_maven_classifier(os, available):
    os_name = "osx" if "mac" in os.name.lower() else "linux" if "linux" in os.name.lower() else "windows" if "windows" in os.name.lower() else ""
    arch = os.arch.lower()
    cpu = "aarch_64" if arch in ["aarch64", "arm64"] else "x86_64" if arch in ["x86_64", "amd64"] else ""
    candidate = os_name + "-" + cpu
    return candidate if candidate in available else None

def _has_locked_file(lock_data, node):
    """Whether the Maven lock records a file for a node: a POM-only artifact, which aggregates others, has none."""
    fields = node["coordinates"]
    artifacts = lock_data["artifacts"]
    artifact = artifacts.get(node["coordinateKey"]) or artifacts.get(fields["groupId"] + ":" + fields["artifactId"])
    return artifact != None and any([sha != None for sha in artifact.get("shasums", {}).values()])

def _locked_artifact(rctx, lock_data, node, output_root):
    """Where one exact Maven-lock artifact is downloaded from and to, and its checksum."""
    fields = node["coordinates"]
    coordinate_key = node["coordinateKey"]
    artifacts = lock_data["artifacts"]
    artifact_key = coordinate_key if coordinate_key in artifacts else fields["groupId"] + ":" + fields["artifactId"]
    if artifact_key not in artifacts and fields["type"] != "jar":
        artifact_key += ":" + fields["type"]
    artifact = artifacts.get(artifact_key)
    if artifact == None:
        fail("Maven lock has no artifact file entry for '{}'".format(coordinate_key))
    shasums = artifact.get("shasums", {})
    classifier = fields["classifier"]
    sha_key = classifier or ("jar" if fields["type"] in ["jar", "bundle", "test-jar"] else fields["type"])
    if sha_key not in shasums:
        if len(shasums) == 1:
            sha_key = shasums.keys()[0]
            classifier = "" if sha_key == "jar" else sha_key
        else:
            sha_key = _host_maven_classifier(rctx.os, shasums)
            if sha_key == None:
                fail("Maven artifact '{}' has no file for host {} {}".format(coordinate_key, rctx.os.name, rctx.os.arch))
            classifier = sha_key
    extension = "jar" if fields["type"] in ["jar", "bundle", "test-jar"] else fields["type"]
    suffix = ("-" + classifier) if classifier else ""
    filename = "{}-{}{}.{}".format(fields["artifactId"], fields["version"], suffix, extension)
    relative_path = "{}/{}/{}/{}".format(
        fields["groupId"].replace(".", "/"),
        fields["artifactId"],
        fields["version"],
        filename,
    )
    return struct(
        output = output_root + "/" + relative_path,
        relative_path = relative_path,
        sha256 = shasums[sha_key],
        url = [repository.removesuffix("/") + "/" + relative_path for repository in rctx.attr.artifact_repositories],
    )

def _download_locked_artifacts(rctx, artifacts):
    """Downloads Maven-lock artifacts through Bazel's verified downloader, in parallel.

    Every download is started before any is awaited, so they proceed concurrently up to
    Bazel's `--http_max_parallel_downloads`. Two nodes can name the same file, so each
    output is downloaded once. Returns the absolute paths in the order of `artifacts`.
    """
    pending = {}
    for artifact in artifacts:
        if artifact.output not in pending:
            pending[artifact.output] = rctx.download(
                url = artifact.url,
                output = artifact.output,
                sha256 = artifact.sha256,
                block = False,
            )
    for download in pending.values():
        download.wait()
    return [str(rctx.path(artifact.output)) for artifact in artifacts]

# How many runtime jars the descriptor scan downloads at once. A batch is fetched in
# parallel, then read and deleted before the next batch starts, which bounds the disk the
# scan uses while keeping the downloader busy.
_DESCRIPTOR_SCAN_BATCH = 64

_EXTRACT_DESCRIPTORS_PY = """\
import os, sys, zipfile
entry = "META-INF/quarkus-extension.properties"
out_root = sys.argv[1]
for idx, jar_path in enumerate(sys.argv[2:]):
    with zipfile.ZipFile(jar_path) as zf:
        if entry in zf.namelist():
            dest = os.path.join(out_root, str(idx), entry)
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with open(dest, "wb") as f:
                f.write(zf.read(entry))
"""

def _scan_locked_descriptors(rctx, lock_data, indexes, direct_artifacts):
    """Reads Quarkus descriptors from every Maven-locked runtime artifact the direct ones reach.

    Quarkus's own resolver (`ApplicationDependencyResolver.resolveExtensionInfo`) opens
    `META-INF/quarkus-extension.properties` in every runtime node of the graph, direct or
    transitive, and takes its deployment artifact and `conditional-dependencies` from there.
    An extension that arrives only through another extension's POM — `quarkus-amazon-common`
    behind `quarkus-amazon-s3` — is therefore a full participant: its descriptor is the only
    place its conditional dependencies (the SDK transport extensions) are declared, so a scan
    limited to the direct artifacts never activates them and the async client they produce
    is missing at augmentation.

    The scan walks the lock graph's closure of the direct artifacts, so every jar Quarkus
    would open is opened here too. Each jar is discarded once its descriptor has been read:
    the closure is the whole runtime classpath, and keeping it extracted would cost gigabytes
    for a few properties files. The jars are downloaded in parallel batches of
    `_DESCRIPTOR_SCAN_BATCH`, and a batch is read and deleted before the next is fetched, so
    no more than one batch of jars is on disk at a time.
    """
    descriptors = {}
    jars = [
        indexes.by_key[key]
        for key in sorted(_closure(direct_artifacts, indexes.by_key).keys())
        if indexes.by_key[key]["coordinates"]["type"] in ["jar", "bundle", "test-jar"] and
           "_sjs1_" not in indexes.by_key[key]["coordinates"]["artifactId"] and
           _has_locked_file(lock_data, indexes.by_key[key])
    ]
    python3 = rctx.which("python3")
    for start in range(0, len(jars), _DESCRIPTOR_SCAN_BATCH):
        batch = jars[start:start + _DESCRIPTOR_SCAN_BATCH]
        paths = _download_locked_artifacts(rctx, [
            _locked_artifact(rctx, lock_data, node, "descriptor-artifacts")
            for node in batch
        ])
        if python3 != None:
            result = rctx.execute([python3, "-c", _EXTRACT_DESCRIPTORS_PY, "descriptor-scan"] + paths)
            if result.return_code != 0:
                fail("Failed to scan Quarkus extension descriptors: " + result.stderr)
        for offset in range(len(batch)):
            node = batch[offset]
            artifact = paths[offset]
            output = "descriptor-scan/{}".format(offset)
            if python3 == None:
                rctx.extract(artifact, output)
            descriptor_path = rctx.path(output + "/META-INF/quarkus-extension.properties")
            props = _properties(rctx.read(descriptor_path)) if descriptor_path.exists else None
            if python3 == None:
                rctx.delete(output)
            if props == None:
                continue
            deployment = props.get("deployment-artifact", "").strip()
            if not deployment:
                fail("Quarkus extension descriptor in {} has no deployment-artifact property".format(artifact))
            runtime = _normalize_coordinate(_canonical_coordinate(node["coordinates"]))
            descriptor = {
                "conditionalDependencies": [_normalize_coordinate(value) for value in _words(props.get("conditional-dependencies", ""))],
                "conditionalDevDependencies": [_normalize_coordinate(value) for value in _words(props.get("conditional-dev-dependencies", ""))],
                "dependencyConditions": _words(props.get("dependency-condition", "")),
                "deploymentArtifact": _normalize_coordinate(deployment),
                "runtimeArtifact": runtime,
            }
            previous = descriptors.get(runtime)
            if previous != None and previous != descriptor:
                fail("Runtime artifact '{}' has conflicting extension descriptors".format(runtime))
            descriptors[runtime] = descriptor
        if python3 != None:
            rctx.delete("descriptor-scan")
        for artifact in paths:
            rctx.delete(artifact)
    rctx.delete("descriptor-artifacts")
    return [descriptors[key] for key in sorted(descriptors)]

def _catalog_indexes(catalog):
    by_key = {node["coordinateKey"]: node for node in catalog["nodes"]}
    by_coordinate = {_canonical_coordinate(node["coordinates"]): node for node in catalog["nodes"]}
    return struct(by_coordinate = by_coordinate, by_key = by_key)

def _root_keys(coordinates, indexes, label):
    keys = []
    seen = {}
    absent = []
    for coordinate in coordinates:
        normalized = _normalize_coordinate(coordinate)
        node = indexes.by_coordinate.get(normalized)
        if node == None:
            if normalized not in absent:
                absent.append(normalized)
            continue
        key = node["coordinateKey"]
        if key not in seen:
            seen[key] = True
            keys.append(key)
    if absent:
        # Every one at once: each repin can then add them all.
        fail("{} {} absent from the Maven lock; add {} to maven.install artifacts and repin:\n  {}".format(
            label + "s" if len(absent) > 1 else label,
            "are" if len(absent) > 1 else "is",
            "them" if len(absent) > 1 else "it",
            "\n  ".join(absent),
        ))
    return keys

def _closure(root_keys, nodes_by_key):
    selected = {key: True for key in root_keys}
    for _ in nodes_by_key:
        changed = False
        for key in sorted(selected.keys()):
            node = nodes_by_key.get(key)
            if node == None:
                fail("Maven lock graph references missing artifact '{}'".format(key))
            for dependency in node["dependencies"]:
                if dependency not in nodes_by_key:
                    fail("Maven lock graph contains an unresolved edge from '{}' to '{}'".format(key, dependency))
                if dependency not in selected:
                    selected[dependency] = True
                    changed = True
        if not changed:
            break
    return selected

def _catalog_nodes(selected, indexes, repo_paths):
    nodes = []
    for key in sorted(selected):
        node = indexes.by_key[key]
        coordinate = _canonical_coordinate(node["coordinates"])
        artifact_path = repo_paths.get(coordinate)
        if artifact_path == None:
            fail("Maven-locked artifact '{}' has no materialized file".format(coordinate))
        nodes.append({
            "coordinate": coordinate,
            "dependencies": [
                _canonical_coordinate(indexes.by_key[dependency]["coordinates"])
                for dependency in node["dependencies"]
            ],
            "exclusions": node["exclusions"],
            "repoPath": artifact_path,
        })
    return nodes

def _build_time_artifact_key(coordinate):
    """Maps a declared build-time artifact to the lock's coordinate key.

    Declarations are `groupId:artifactId` (the platform BOM supplies the version) or
    `groupId:artifactId:version`; the lock keys a plain jar by `groupId:artifactId`.
    """
    parts = coordinate.split(":")
    if len(parts) not in [2, 3] or not parts[0] or not parts[1]:
        fail("Invalid build-time artifact '{}': expected groupId:artifactId or groupId:artifactId:version".format(coordinate))
    return parts[0] + ":" + parts[1]

def _validate_build_time_artifacts(declared, indexes, build_roots):
    """Rejects a declared build-time artifact that no descriptor in the lock names.

    The workspace declares these artifacts in its Maven install for one reason only: a
    descriptor scanned from the lock's runtime closure names them (deployment artifacts,
    conditional dependencies) or rules_quarkus itself needs them (the dev-mode bootstrap).
    Maven cannot reach any of them from the application's own dependencies, so an entry
    nothing names would sit in the lock forever. The converse — a descriptor naming an
    artifact the lock lacks — fails where the roots are resolved.
    """
    unjustified = []
    for coordinate in declared:
        key = _build_time_artifact_key(coordinate)
        if key not in indexes.by_key:
            fail("Build-time artifact '{}' is absent from the Maven lock; repin after changing maven.install".format(coordinate))
        if key not in build_roots:
            unjustified.append(coordinate)
    if unjustified:
        fail(
            "Build-time artifacts that no Quarkus extension descriptor in the lock's runtime closure " +
            "names as a deployment artifact or conditional dependency, and that are not the dev-mode " +
            "bootstrap: {}. Remove them from build_time_artifacts and maven.install, then repin".format(
                ", ".join(unjustified),
            ),
        )

def _materialize_locked_maven_graph(rctx):
    """Builds every generated catalog from the rules_jvm_external Maven lock."""
    lock_data = json.decode(rctx.read(rctx.attr.lock_file))
    runtime_catalog = _runtime_catalog(lock_data, rctx.attr.runtime_target_overrides)
    indexes = _catalog_indexes(runtime_catalog)
    descriptors = _scan_locked_descriptors(rctx, lock_data, indexes, runtime_catalog["directArtifacts"])

    deployment_coordinates = [descriptor["deploymentArtifact"] for descriptor in descriptors]
    deployment_coordinates.append("io.quarkus:quarkus-core-deployment:" + rctx.attr.quarkus_version)
    conditional_coordinates = []
    for descriptor in descriptors:
        conditional_coordinates.extend(descriptor["conditionalDependencies"])
        conditional_coordinates.extend(descriptor["conditionalDevDependencies"])

    deployment_roots = _root_keys(deployment_coordinates, indexes, "Descriptor-declared deployment artifact")
    conditional_roots = _root_keys(conditional_coordinates, indexes, "Descriptor-declared conditional artifact")
    core_roots = _root_keys([
        "io.quarkus:quarkus-bootstrap-maven-resolver:" + rctx.attr.quarkus_version,
        "io.quarkus:quarkus-core-deployment:" + rctx.attr.quarkus_version,
    ], indexes, "Dev-mode Maven infrastructure artifact")

    deployment_selected = _closure(deployment_roots + core_roots, indexes.by_key)
    conditional_selected = _closure(conditional_roots, indexes.by_key)
    core_selected = _closure(core_roots, indexes.by_key)

    build_roots = {key: True for key in deployment_roots + conditional_roots + core_roots}
    _validate_build_time_artifacts(rctx.attr.build_time_artifacts, indexes, build_roots)
    runtime_catalog["directArtifacts"] = [key for key in runtime_catalog["directArtifacts"] if key not in build_roots]

    selected_keys = dict(deployment_selected)
    selected_keys.update(conditional_selected)
    selected_nodes = [indexes.by_key[key] for key in sorted(selected_keys)]
    files = {
        _canonical_coordinate(node["coordinates"]): _locked_artifact(rctx, lock_data, node, "locked-artifacts")
        for node in selected_nodes
    }

    deployment_jars = []
    deployment_artifacts = []
    core_paths = {}
    for key in sorted(deployment_selected):
        coordinate = _canonical_coordinate(indexes.by_key[key]["coordinates"])
        artifact = files.get(coordinate)
        if artifact == None:
            fail("Maven lock artifact '{}' has no Bazel file label".format(coordinate))
        if artifact.relative_path.endswith(".jar"):
            deployment_jars.append(artifact)
        else:
            deployment_artifacts.append(artifact)
        if key in core_selected:
            core_paths[artifact.relative_path] = True

    conditional_jars = []
    for key in sorted(conditional_selected):
        coordinate = _canonical_coordinate(indexes.by_key[key]["coordinates"])
        artifact = files.get(coordinate)
        if artifact == None:
            fail("Maven lock artifact '{}' has no Bazel file label".format(coordinate))
        if artifact.relative_path.endswith(".jar"):
            conditional_jars.append(artifact)

    conditional_repo_paths_by_file = _write_conditional_build(rctx, conditional_jars)
    deployment_repo_paths_by_file = _write_deployment_build(rctx, deployment_jars, core_paths, deployment_artifacts)
    deployment_repo_paths = {
        coordinate: deployment_repo_paths_by_file[artifact.relative_path]
        for coordinate, artifact in files.items()
        if artifact.relative_path in deployment_repo_paths_by_file
    }
    conditional_repo_paths = {
        coordinate: conditional_repo_paths_by_file[artifact.relative_path]
        for coordinate, artifact in files.items()
        if artifact.relative_path in conditional_repo_paths_by_file
    }

    deployment_catalog = {
        "conflictResolution": {},
        "droppedRoots": [],
        "nodes": _catalog_nodes(deployment_selected, indexes, deployment_repo_paths),
        "resolver": "maven",
        "resolverReportVersion": str(lock_data.get("version", "")),
        "roots": sorted([_canonical_coordinate(indexes.by_key[key]["coordinates"]) for key in deployment_roots]),
        "schemaVersion": "quarkus-bazel-deployment-catalog-v1",
    }
    conditional_catalog = {
        "conflictResolution": {},
        "extensions": descriptors,
        "nodes": _catalog_nodes(conditional_selected, indexes, conditional_repo_paths),
        "resolver": "maven",
        "resolverReportVersion": str(lock_data.get("version", "")),
        "roots": sorted([_canonical_coordinate(indexes.by_key[key]["coordinates"]) for key in conditional_roots]),
        "schemaVersion": "quarkus-bazel-conditional-catalog-v1",
    }
    rctx.file("model/runtime-catalog-v1.json", json.encode(runtime_catalog) + "\n")
    rctx.file("model/deployment-catalog-v1.json", json.encode(deployment_catalog) + "\n")
    rctx.file("model/conditional-catalog-v1.json", json.encode(conditional_catalog) + "\n")

# ---- Repository rule ----

def _rules_quarkus_repo_impl(rctx):
    """Creates the unified @rules_quarkus repository.

    Contains:
      - quarkus/defs.bzl: public macros
      - model/: the runtime, deployment, conditional, and platform catalogs
      - deployment/: java_library targets for deployment jars
    """

    # A Quarkus patch upgrade changes the application's Maven inputs and the exact
    # deployment coordinates together. `REPIN=1 bazel run @maven//:pin` must be able
    # to produce that new lock before descriptor validation reads it; otherwise the
    # extension rejects the old lock and makes the documented pin command impossible.
    # Repository rules declare REPIN as an environment dependency below, so this
    # bootstrap repository cannot be reused by an ordinary build after the pin.
    if rctx.os.environ.get("REPIN") != "1":
        _materialize_locked_maven_graph(rctx)
    _write_platform_catalog(rctx)
    _write_test_jvm_entry_point_build(rctx)

    rctx.file("BUILD.bazel", content = """\
package(default_visibility = ["//visibility:public"])
""")

    rctx.file("quarkus/BUILD.bazel", content = """\
package(default_visibility = ["//visibility:public"])
exports_files(["defs.bzl"])
""")

    rctx.file("model/BUILD.bazel", content = """\
package(default_visibility = ["//visibility:public"])
exports_files([
    "conditional-catalog-v1.json",
    "deployment-catalog-v1.json",
    "platform-catalog-v1.json",
    "runtime-catalog-v1.json",
])
filegroup(name = "conditional_catalog", srcs = ["conditional-catalog-v1.json"])
filegroup(name = "deployment_catalog", srcs = ["deployment-catalog-v1.json"])
filegroup(name = "platform_catalog", srcs = ["platform-catalog-v1.json"])
filegroup(name = "platform_properties", srcs = glob(["platform-properties/**/*.properties"]))
filegroup(name = "runtime_catalog", srcs = ["runtime-catalog-v1.json"])
""")

    rctx.file(
        "quarkus/defs.bzl",
        content = _DEFS_BZL_TEMPLATE.format(
            minor = _sanitize_version(_extract_minor_version(rctx.attr.quarkus_version)),
            version = rctx.attr.quarkus_version,
        ),
    )

_rules_quarkus_repo = repository_rule(
    implementation = _rules_quarkus_repo_impl,
    attrs = {
        "artifact_repositories": attr.string_list(
            default = [MAVEN_CENTRAL],
            doc = "Maven repository URLs used by Bazel's checksum-verified downloader.",
        ),
        "build_time_artifacts": attr.string_list(
            doc = "Workspace-declared descriptor-named artifacts, validated against the descriptor scan.",
        ),
        "lock_file": attr.label(doc = "rules_jvm_external v3 lock file used for the runtime catalog."),
        "platform_boms": attr.string_list(mandatory = True, doc = "Quarkus platform BOMs in G:A:V form."),
        "platform_properties": attr.string_dict(doc = "Explicit Quarkus platform property overrides."),
        "runtime_target_overrides": attr.string_dict(
            doc = "Maven coordinate keys mapped to target names when maven.override replaces a locked artifact.",
        ),
        "quarkus_version": attr.string(mandatory = True, doc = "Quarkus version."),
        "_directory_indexes_patch": attr.label(default = Label("//quarkus/patches:directory_indexes.patch")),
    },
    environ = ["REPIN"],
)

# ---- Module extension ----

def _quarkus_impl(mctx):
    # Collect toolchain tags from every module, root module first: the root's
    # choice wins, but a single fixed @rules_quarkus repo means only one
    # Quarkus version per workspace — conflicting requests must fail loudly
    # instead of silently using whichever tag happens to come first.
    root_tags = []
    dep_tags = []
    for mod in mctx.modules:
        for tag in mod.tags.toolchain:
            if mod.is_root:
                root_tags.append(tag)
            else:
                dep_tags.append(tag)
    ordered_tags = root_tags + dep_tags
    if not ordered_tags:
        fail("quarkus.toolchain() must be called in MODULE.bazel")

    tc = ordered_tags[0]
    for tag in ordered_tags[1:]:
        if tag.quarkus_version != tc.quarkus_version:
            fail(("Conflicting quarkus.toolchain() versions requested: '{}' and '{}'. " +
                  "A workspace supports a single Quarkus version; align the " +
                  "quarkus_version attributes (the root module's choice wins ties).").format(
                tc.quarkus_version,
                tag.quarkus_version,
            ))

    version = tc.quarkus_version
    _validate_version(version)

    if not tc.lock_file:
        fail("quarkus.toolchain(lock_file = ...) is required for Maven-owned dependency resolution")
    lock_data = json.decode(mctx.read(tc.lock_file))

    repo_attrs = {
        "artifact_repositories": tc.artifact_repositories or [MAVEN_CENTRAL],
        "name": "rules_quarkus",
        "quarkus_version": version,
        "platform_boms": tc.platform_boms or ["io.quarkus.platform:quarkus-bom:" + version],
        "platform_properties": tc.platform_properties,
        "runtime_target_overrides": tc.runtime_target_overrides,
    }
    repo_attrs["lock_file"] = tc.lock_file
    repo_attrs["build_time_artifacts"] = tc.build_time_artifacts

    _rules_quarkus_repo(**repo_attrs)

_toolchain_tag = tag_class(
    attrs = {
        "artifact_repositories": attr.string_list(
            doc = "Maven repositories containing every artifact in lock_file.",
        ),
        "build_time_artifacts": attr.string_list(
            doc = "The artifacts the workspace added to its Maven install only because Quarkus " +
                  "descriptors name them: deployment artifacts, conditional dependencies, and " +
                  "the dev-mode bootstrap. Each is groupId:artifactId or groupId:artifactId:version. " +
                  "Repository setup fails when an entry is named by no descriptor in the lock's " +
                  "runtime closure, so the list cannot go stale.",
        ),
        "lock_file": attr.label(
            doc = "Path to a rules_jvm_external v3 maven_install.json for descriptor-driven extension discovery.",
        ),
        "platform_boms": attr.string_list(
            doc = "Quarkus platform BOM imports as groupId:artifactId:version. Defaults to the standard Quarkus platform BOM.",
        ),
        "platform_properties": attr.string_dict(
            doc = "Additional or overriding Quarkus platform properties. Custom platform release-info properties are supported.",
        ),
        "runtime_target_overrides": attr.string_dict(
            doc = "Maven coordinate keys mapped to Bazel target names supplied by maven.override.",
        ),
        "quarkus_version": attr.string(
            mandatory = True,
            doc = "The Quarkus version to use. Must be one of: " +
                  ", ".join([SUPPORTED_VERSIONS[m] for m in sorted(SUPPORTED_VERSIONS)]) + ".",
        ),
    },
)

quarkus = module_extension(
    implementation = _quarkus_impl,
    tag_classes = {"toolchain": _toolchain_tag},
    doc = "Configures Quarkus toolchain and auto-resolves deployment artifacts.",
)
