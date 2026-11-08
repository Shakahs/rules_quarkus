"Unit tests for Quarkus JUnit ConsoleLauncher argument construction."

load("@bazel_skylib//lib:unittest.bzl", "asserts", "unittest")
load(":quarkus_test_impl.bzl", "build_property_jvm_flags_for_test", "build_test_args_for_test", "integration_version_error_for_test", "quarkus_jacoco_present_for_test", "resolve_maven_artifact_replacements")
load(":application_model_aspect.bzl", "maven_repository_path")

def _maven_artifact_replacements_test_impl(ctx):
    env = unittest.begin(ctx)
    runtime = struct(path = "runtime/processed_driver-bundle-1.63.0.jar")
    coordinate_path = maven_repository_path("com.microsoft.playwright:driver-bundle:1.63.0")
    deployment = struct(path = "external/catalog/deployment/jars/" + coordinate_path)
    conditional = struct(path = "external/catalog/conditional/jars/" + coordinate_path)
    different_version = struct(path = "external/catalog/deployment/jars/" + maven_repository_path("com.microsoft.playwright:driver-bundle:1.62.0"))
    different_group = struct(path = "external/catalog/deployment/jars/" + maven_repository_path("other.group:driver-bundle:1.63.0"))
    classifier = struct(path = "external/catalog/deployment/jars/" + maven_repository_path("com.microsoft.playwright:driver-bundle:jar:tests:1.63.0"))
    artifacts = [deployment, conditional, different_version, different_group, classifier]
    records = [(coordinate_path, runtime)]
    asserts.equals(env, {deployment.path: runtime, conditional.path: runtime}, resolve_maven_artifact_replacements(artifacts, [runtime], records))
    asserts.equals(env, {}, resolve_maven_artifact_replacements(artifacts, [], records))
    asserts.equals(env, "com/microsoft/playwright/driver-bundle/1.63.0/driver-bundle-1.63.0-tests.jar", maven_repository_path("com.microsoft.playwright:driver-bundle:jar:tests:1.63.0"))
    return unittest.end(env)

maven_artifact_replacements_test = unittest.make(_maven_artifact_replacements_test_impl)

def _build_property_jvm_flags_test_impl(ctx):
    env = unittest.begin(ctx)
    asserts.equals(
        env,
        ["'-Da=two words'", "'-Dkey: with whitespace=value'", "'-Dz=last'"],
        build_property_jvm_flags_for_test({
            "z": "last",
            "a": "two words",
            "key: with whitespace": "value",
        }),
    )
    return unittest.end(env)

build_property_jvm_flags_test = unittest.make(_build_property_jvm_flags_test_impl)

def _unit_test_args_test_impl(ctx):
    env = unittest.begin(ctx)
    asserts.equals(
        env,
        "execute --fail-if-no-tests --select-package=smoke --select-class=smoke.GreetingResourceTest --exclude-classname=.*IT$",
        build_test_args_for_test(
            ["smoke"],
            ["smoke.GreetingResourceTest"],
            True,
            False,
        ),
    )
    return unittest.end(env)

unit_test_args_test = unittest.make(_unit_test_args_test_impl)

def _fail_fast_test_args_test_impl(ctx):
    env = unittest.begin(ctx)
    asserts.equals(
        env,
        "execute --fail-if-no-tests --fail-fast --select-class=smoke.GreetingResourceTest --exclude-classname=.*IT$",
        build_test_args_for_test(
            [],
            ["smoke.GreetingResourceTest"],
            True,
            True,
        ),
    )
    return unittest.end(env)

fail_fast_test_args_test = unittest.make(_fail_fast_test_args_test_impl)

def _integration_test_args_test_impl(ctx):
    env = unittest.begin(ctx)
    asserts.equals(
        env,
        "execute --fail-if-no-tests --select-package=smoke --select-class=smoke.ExplicitIntegrationTest --include-classname=(.*IT$|^smoke\\.ExplicitIntegrationTest$)",
        build_test_args_for_test(
            ["smoke"],
            ["smoke.ExplicitIntegrationTest"],
            True,
            False,
            integration = True,
        ),
    )
    return unittest.end(env)

integration_test_args_test = unittest.make(_integration_test_args_test_impl)

def _integration_version_test_impl(ctx):
    env = unittest.begin(ctx)
    asserts.equals(
        env,
        "",
        integration_version_error_for_test("integration_test", "3.33.2", "//:app", "3.33.2"),
    )
    asserts.equals(
        env,
        "quarkus_integration_test rule 'integration_test' uses Quarkus 3.33.2, but app '//:app' was built with Quarkus 3.27.4",
        integration_version_error_for_test("integration_test", "3.33.2", "//:app", "3.27.4"),
    )
    return unittest.end(env)

integration_version_test = unittest.make(_integration_version_test_impl)

def _quarkus_jacoco_present_test_impl(ctx):
    env = unittest.begin(ctx)

    # Unit tests keep quarkus-jacoco's own report; the launcher, not this flag,
    # is what turns it off while Bazel coverage collects.
    asserts.true(env, quarkus_jacoco_present_for_test(False, True))
    asserts.false(env, quarkus_jacoco_present_for_test(False, False))

    # Integration tests run the app out of process, so quarkus-jacoco cannot report.
    asserts.false(env, quarkus_jacoco_present_for_test(True, True))
    return unittest.end(env)

quarkus_jacoco_present_test = unittest.make(_quarkus_jacoco_present_test_impl)

def quarkus_test_impl_test_suite(name = "quarkus_test_impl_tests"):
    unittest.suite(
        name,
        maven_artifact_replacements_test,
        build_property_jvm_flags_test,
        integration_test_args_test,
        integration_version_test,
        quarkus_jacoco_present_test,
        unit_test_args_test,
        fail_fast_test_args_test,
    )
