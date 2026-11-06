"""Consumer-workspace integration test for the Quarkus session lifecycle."""

load("@rules_java//java:java_library.bzl", "java_library")
load("@rules_java//java:java_import.bzl", "java_import")
load("@rules_java//java:java_test.bzl", "java_test")

def quarkus_session_lifecycle_test(name, quarkus_test):
    """Builds the fixture as consumer application code against its selected Quarkus version."""
    # Export-only modules still have an empty class directory in the application model.
    java_library(
        name = name + "_empty_module",
        testonly = True,
        srcs = [Label("//quarkus/testing/runtime:PackageOnlyModule.java")],
    )
    java_import(
        name = name + "_worker_support",
        testonly = True,
        jars = [Label("//quarkus/testing/runtime:worker_support")],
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
        name = name + "_fixtures",
        testonly = True,
        srcs = [
            Label("//quarkus/testing/runtime:SessionConsoleCommand.java"),
            Label("//quarkus/testing/runtime:GuestTestWorker.java"),
            Label("//quarkus/testing/runtime:FirstApplicationRequestTest.java"),
            Label("//quarkus/testing/runtime:FailedApplicationRequestTest.java"),
            Label("//quarkus/testing/runtime:SecondApplicationRequestTest.java"),
            Label("//quarkus/testing/runtime:NativeFirstApplicationRequestTest.java"),
            Label("//quarkus/testing/runtime:NativeSecondApplicationRequestTest.java"),
            Label("//quarkus/testing/runtime:SessionQuarkusApplicationTest.java"),
        ],
        deps = [
            ":" + name + "_application",
            ":" + name + "_empty_module",
            ":" + name + "_worker_support",
            "@maven//:io_quarkus_quarkus_arc",
            "@maven//:io_quarkus_quarkus_core",
            "@maven//:io_quarkus_quarkus_junit",
            "@maven//:jakarta_enterprise_jakarta_enterprise_cdi_api",
            "@maven//:jakarta_inject_jakarta_inject_api",
            "@maven//:org_junit_jupiter_junit_jupiter_api",
            "@maven//:org_junit_platform_junit_platform_console_standalone",
        ],
    )
    quarkus_test(
        name = name,
        deps = [":" + name + "_fixtures"],
        session_lifecycle = "@rules_quarkus//testing:session_lifecycle",
        test_classes = ["com.clementguillot.quarkifier.testing.SessionQuarkusApplicationTest"],
        jvm_flags = ["-Drules.quarkus.test.reuse-application=true"],
        exec_properties = {
            "test.workload-isolation-type": "firecracker",
            "test.init-dockerd": "false",
            "test.recycle-runner": "true",
            "test.allow-remote-snapshots": "true",
            "test.runner-recycling-key": "quarkus-direct-test-worker-v1",
            "test.EstimatedCPU": "1",
            "test.EstimatedMemory": "2GB",
        },
    )
    for suffix, test_class in [
        ("native_first", "NativeFirstApplicationRequestTest"),
        ("native_second", "NativeSecondApplicationRequestTest"),
    ]:
        quarkus_test(
            name = name + "_" + suffix,
            deps = [":" + name + "_fixtures"],
            reuse_runtime = True,
            test_classes = ["com.clementguillot.quarkifier.testing.application." + test_class],
            exec_properties = {
                "test.workload-isolation-type": "firecracker",
                "test.init-dockerd": "false",
                "test.recycle-runner": "true",
                "test.allow-remote-snapshots": "true",
                "test.runner-recycling-key": "quarkus-direct-native-test-worker-v1",
                "test.EstimatedCPU": "2",
                "test.EstimatedMemory": "3GB",
            },
        )
    java_test(
        name = name + "_native_launchers",
        srcs = [Label("//quarkus/testing/runtime:NativeTestLauncherTest.java")],
        main_class = "org.junit.platform.console.ConsoleLauncher",
        use_testrunner = False,
        args = ["execute", "--select-class=com.clementguillot.quarkifier.testing.NativeTestLauncherTest", "--fail-if-no-tests"],
        data = [":" + name + "_native_first", ":" + name + "_native_second", ":" + name + "_reuse_disabled"],
        env = {
            "FIRST_NATIVE_TEST": "$(rootpath :" + name + "_native_first)",
            "SECOND_NATIVE_TEST": "$(rootpath :" + name + "_native_second)",
            "REUSE_DISABLED_TEST": "$(rootpath :" + name + "_reuse_disabled)",
        },
        deps = [
            "@maven//:org_junit_jupiter_junit_jupiter_api",
            "@maven//:org_junit_platform_junit_platform_console_standalone",
        ],
        exec_properties = {
            "test.workload-isolation-type": "firecracker",
            "test.init-dockerd": "false",
            "test.recycle-runner": "true",
            "test.allow-remote-snapshots": "true",
            "test.runner-recycling-key": "quarkus-direct-native-test-worker-v1",
            "test.preserve-workspace": "true",
            "test.EstimatedCPU": "2",
            "test.EstimatedMemory": "3GB",
            "test.EstimatedFreeDiskBytes": "20GB",
        },
    )
    quarkus_test(
        name = name + "_reuse_disabled",
        deps = [":" + name + "_fixtures"],
        reuse_runtime = False,
        test_classes = ["com.clementguillot.quarkifier.testing.application.NativeFirstApplicationRequestTest"],
    )
