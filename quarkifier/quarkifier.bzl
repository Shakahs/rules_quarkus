"""Macro for declaring per-minor quarkifier targets.

Reduces duplication in BUILD.bazel when adding new Quarkus minor versions.
Each call creates: java_library, java_binary, java_test, and pmd_test targets
suffixed with the sanitized minor version (e.g., _3_40).
"""

load("@rules_java//java:java_binary.bzl", "java_binary")
load("@rules_java//java:java_library.bzl", "java_library")
load("@rules_java//java:java_test.bzl", "java_test")
load("//quarkifier:merge_config_roots.bzl", "merge_config_roots")
load("//tools/lint:linters.bzl", "pmd_test")

def quarkifier_targets(minor, maven_repo):
    """Declares quarkifier library, binary, test, and lint targets for a Quarkus minor version.

    Args:
        minor: Sanitized minor version string (e.g., "3_39", "3_40").
        maven_repo: Maven repository name (e.g., "@maven_3_39", "@maven_3_40").
    """
    lib_name = "quarkifier_lib_" + minor
    bin_name = "quarkifier_" + minor
    test_name = "quarkifier_test_" + minor
    pmd_name = "pmd_test_" + minor
    version_res_name = "version_resources_" + minor

    # Per-minor version properties as a resource-only library with strip prefix
    # so the file lands at the classpath root (same pattern as java_3_XX for sources).
    java_library(
        name = version_res_name,
        resources = native.glob(["src/main/resources_{minor}/**/*".format(minor = minor)]),
        resource_strip_prefix = "quarkifier/src/main/resources_" + minor,
    )

    library_deps = [
        ":" + version_res_name,
        "@bazel_remote_apis//build/bazel/remote/execution/v2:remote_execution_java_proto",
        "@bazel_worker_java//:worker_protocol_java_proto",
        "@bazel_worker_java//src/main/java/com/google/devtools/build/lib/worker:work_request_handlers",
        # Quarkus Bootstrap
        maven_repo + "//:io_quarkus_quarkus_bootstrap_app_model",
        maven_repo + "//:io_quarkus_quarkus_bootstrap_core",
        maven_repo + "//:io_quarkus_quarkus_bootstrap_runner",
        # Quarkus Core + deployment (contains AugmentActionImpl)
        maven_repo + "//:io_quarkus_quarkus_core",
        maven_repo + "//:io_quarkus_quarkus_core_deployment",
        # HotReplacementSetup, which the dev session's hook implements.
        maven_repo + "//:io_quarkus_quarkus_development_mode_spi",
        # ArC runtime needs to be in the deploy jar so ASM's ClassWriter can resolve
        # types like io.quarkus.arc.impl.ParameterizedTypeImpl during augmentation.
        maven_repo + "//:io_quarkus_arc_arc",
        # CLI framework
        maven_repo + "//:info_picocli_picocli",
        # Logging
        maven_repo + "//:org_jboss_logging_jboss_logging",
        # Parse SmallRye configuration expressions so every referenced
        # value can be checked for hermetic source provenance.
        maven_repo + "//:io_smallrye_common_smallrye_common_expression",
        # Writes a JVM package as a container image layer (FastJarImageLayer).
        maven_repo + "//:org_apache_commons_commons_compress",
        # Maps the model transport's JSON documents (TransportDocumentMapper).
        maven_repo + "//:com_fasterxml_jackson_core_jackson_annotations",
        maven_repo + "//:com_fasterxml_jackson_core_jackson_core",
        maven_repo + "//:com_fasterxml_jackson_core_jackson_databind",
        # Parses the tab-separated manifests (TabSeparatedManifestReader).
        maven_repo + "//:org_apache_commons_commons_csv",
    ]

    # singlejar copies ordinary resources from the first jar that provides them.
    # Put the combined registrations in the Quarkifier's own jar before its dependencies.
    config_roots_name = "config_roots_" + minor
    merge_config_roots(name = config_roots_name, deps = library_deps)

    java_library(
        name = lib_name,
        srcs = native.glob(["src/main/java/**/*.java"]) + native.glob(["src/main/java_{minor}/**/*.java".format(minor = minor)]),
        # VirtualThreadFileOperations runs its file operations in StructuredTaskScope, a preview
        # API in Java 25: every compilation reading the class and every JVM running it enables
        # preview features.
        javacopts = ["--enable-preview"],
        resources = native.glob(["src/main/resources/**/*"]) + [":" + config_roots_name],
        visibility = ["//quarkifier:__pkg__"],
        deps = library_deps,
    )

    java_binary(
        name = bin_name,
        jvm_flags = ["-XX:+UseCompactObjectHeaders", "--enable-preview"],
        main_class = "com.clementguillot.quarkifier.QuarkifierLauncher",
        visibility = ["//visibility:public"],
        runtime_deps = [":" + lib_name],
    )

    java_test(
        name = test_name,
        srcs = native.glob(["src/test/java/**/*.java"]),
        args = [
            "execute",
            "--select-package=com.clementguillot.quarkifier",
            "--fail-if-no-tests",
        ],
        javacopts = ["--enable-preview"],
        jvm_flags = ["--enable-preview"],
        main_class = "org.junit.platform.console.ConsoleLauncher",
        use_testrunner = False,
        deps = [
            ":" + lib_name,
            "@bazel_remote_apis//build/bazel/remote/execution/v2:remote_execution_java_proto",
            "@bazel_worker_java//:worker_protocol_java_proto",
            "@protobuf//java/core",
            maven_repo + "//:com_fasterxml_jackson_core_jackson_core",
            maven_repo + "//:com_fasterxml_jackson_core_jackson_databind",
            maven_repo + "//:io_quarkus_quarkus_bootstrap_app_model",
            maven_repo + "//:io_quarkus_quarkus_bootstrap_core",
            # CodeGenerationExecutorTest pins the CodeGenerator.initAndRun
            # signature this minor compiles against.
            maven_repo + "//:io_quarkus_quarkus_core_deployment",
            maven_repo + "//:io_quarkus_quarkus_development_mode_spi",
            maven_repo + "//:info_picocli_picocli",
            maven_repo + "//:org_apache_commons_commons_compress",
            maven_repo + "//:org_jboss_logging_jboss_logging",
            maven_repo + "//:org_junit_jupiter_junit_jupiter",
            maven_repo + "//:org_junit_platform_junit_platform_console_standalone",
            maven_repo + "//:org_junit_platform_junit_platform_launcher",
        ],
    )

    pmd_test(
        name = pmd_name,
        srcs = [":" + lib_name],
    )
