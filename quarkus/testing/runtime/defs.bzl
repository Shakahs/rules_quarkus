"""Consumer-workspace integration test for the resident Quarkus test-mode runtime."""

load("@rules_java//java:java_library.bzl", "java_library")
load("@rules_java//java:java_test.bzl", "java_test")

_RUNTIME_EXEC_PROPERTIES = {
    "test.workload-isolation-type": "firecracker",
    "test.init-dockerd": "false",
    "test.recycle-runner": "true",
    "test.allow-remote-snapshots": "true",
    "test.runner-recycling-key": "quarkus-test-mode-runtime-v1",
    "test.EstimatedCPU": "4",
    "test.EstimatedMemory": "16GB",
}

_TEST_CLASS_DEPS = [
    "@maven//:io_quarkus_quarkus_arc",
    "@maven//:io_quarkus_quarkus_core",
    "@maven//:io_quarkus_quarkus_junit",
    "@maven//:jakarta_enterprise_jakarta_enterprise_cdi_api",
    "@maven//:jakarta_inject_jakarta_inject_api",
    "@maven//:org_junit_jupiter_junit_jupiter_api",
]

def quarkus_test_runtime_reuse_test(name, quarkus_test):
    """Runs separate test targets' launchers through one resident test-mode runtime.

    Each test class is its own target over its own library, as the consumer's test classes are.
    The first two share a module structure, so the second reaches the runtime as a hot reload; the
    fixture library's class adds a library, so the runtime starts a new session for it in the same
    JVM. The failing class shows a failed request leaves the runtime serving.

    Args:
        name: The java_test running the launchers in sequence.
        quarkus_test: The consumer's quarkus_test macro.
    """

    # Export-only modules still have an empty class directory in the application model.
    java_library(
        name = name + "_empty_module",
        testonly = True,
        srcs = [Label("//quarkus/testing/runtime:PackageOnlyModule.java")],
    )
    java_library(
        name = name + "_application",
        srcs = [Label("//quarkus/testing/runtime:SessionApplicationLifecycle.java")],
        deps = [
            "@maven//:io_quarkus_quarkus_arc",
            "@maven//:io_quarkus_quarkus_core",
            "@maven//:jakarta_enterprise_jakarta_enterprise_cdi_api",
        ],
    )
    java_library(
        name = name + "_request_record",
        testonly = True,
        srcs = [Label("//quarkus/testing/runtime:TestClassRequestRecord.java")],
        deps = ["@maven//:org_junit_jupiter_junit_jupiter_api"],
    )
    java_library(
        name = name + "_request_fixture",
        testonly = True,
        srcs = [Label("//quarkus/testing/runtime:RequestFixtureLibrary.java")],
    )
    shared_deps = [
        ":" + name + "_application",
        ":" + name + "_empty_module",
        ":" + name + "_request_record",
    ] + _TEST_CLASS_DEPS
    test_class_targets = {
        "first": ("FirstTestClassRequestTest", []),
        "failed": ("FailedTestClassRequestTest", []),
        "second": ("SecondTestClassRequestTest", []),
        "disabled": ("DisabledTestClassRequestTest", []),
        "fixture_library": ("FixtureLibraryRequestTest", [":" + name + "_request_fixture"]),
    }
    for suffix, (test_class, extra_deps) in test_class_targets.items():
        java_library(
            name = name + "_" + suffix + "_classes",
            testonly = True,
            srcs = [Label("//quarkus/testing/runtime:" + test_class + ".java")],
            deps = shared_deps + extra_deps,
        )
        quarkus_test(
            name = name + "_" + suffix,
            deps = [":" + name + "_" + suffix + "_classes"],
            test_classes = ["com.clementguillot.quarkifier.testing.application." + test_class],
            tags = ["manual"],
            exec_properties = _RUNTIME_EXEC_PROPERTIES,
        )
    java_library(
        name = name + "_direct_launcher_classes",
        testonly = True,
        srcs = [Label("//quarkus/testing/runtime:DirectLauncherRequestTest.java")],
        deps = shared_deps,
    )
    quarkus_test(
        name = name + "_reuse_disabled",
        deps = [":" + name + "_direct_launcher_classes"],
        reuse_runtime = False,
        test_classes = ["com.clementguillot.quarkifier.testing.application.DirectLauncherRequestTest"],
        tags = ["manual"],
    )
    java_test(
        name = name,
        srcs = [Label("//quarkus/testing/runtime:NativeTestLauncherTest.java")],
        main_class = "org.junit.platform.console.ConsoleLauncher",
        use_testrunner = False,
        args = ["execute", "--select-class=com.clementguillot.quarkifier.testing.NativeTestLauncherTest", "--fail-if-no-tests"],
        data = [
            ":" + name + "_first",
            ":" + name + "_failed",
            ":" + name + "_second",
            ":" + name + "_disabled",
            ":" + name + "_fixture_library",
            ":" + name + "_reuse_disabled",
        ],
        env = {
            "FIRST_TEST_CLASS_TEST": "$(rootpath :" + name + "_first)",
            "FAILED_TEST_CLASS_TEST": "$(rootpath :" + name + "_failed)",
            "SECOND_TEST_CLASS_TEST": "$(rootpath :" + name + "_second)",
            "DISABLED_TEST_CLASS_TEST": "$(rootpath :" + name + "_disabled)",
            "FIXTURE_LIBRARY_TEST": "$(rootpath :" + name + "_fixture_library)",
            "REUSE_DISABLED_TEST": "$(rootpath :" + name + "_reuse_disabled)",
        },
        deps = [
            "@maven//:org_junit_jupiter_junit_jupiter_api",
            "@maven//:org_junit_platform_junit_platform_console_standalone",
        ],
        # The launchers share the runtime within this one action. Its guest is never recycled: a
        # resumed snapshot would still hold the previous run's runtime, and the first launcher
        # must start one.
        exec_properties = {
            "test.workload-isolation-type": "firecracker",
            "test.init-dockerd": "false",
            "test.EstimatedCPU": "4",
            "test.EstimatedMemory": "16GB",
            "test.EstimatedFreeDiskBytes": "20GB",
        },
    )
