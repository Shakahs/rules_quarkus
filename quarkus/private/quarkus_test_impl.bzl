"""Implementation of the quarkus_test and quarkus_integration_test rules.

Runs Quarkus JUnit 5 tests under Bazel by:
1. Assembling the runtime and deployment classpaths
2. At test time, invoking the quarkifier to serialize an ApplicationModel
   from the actual runfiles jar paths
3. Launching a JUnit Platform session over @QuarkusTest classes
   (TestJvmEntryPoint), or JUnit ConsoleLauncher with metadata for an
   @QuarkusIntegrationTest artifact

The two-phase approach (model generation at test time, not build time) ensures
that jar paths in the ApplicationModel match the actual runfiles locations.
"""

load("@bazel_lib//lib:copy_to_directory.bzl", "copy_to_directory_bin_action")
load("@bazel_skylib//lib:shell.bzl", "shell")
load("@rules_java//java/common:java_common.bzl", "java_common")
load("@rules_java//java/common:java_info.bzl", "JavaInfo")
load("//quarkus:providers.bzl", "QuarkusAppInfo", "QuarkusNativeInfo")
load("//quarkus/private:application_model_aspect.bzl", "QuarkusBazelTargetGraphInfo", "has_maven_artifact", "model_root_ids", "quarkus_application_model_aspect")
load("//quarkus/private:build_properties.bzl", "validate_build_property_keys", "write_build_properties")
load("//quarkus/private:classpath_utils.bzl", "collect_deployment_classpath", "collect_extension_runtime_jars", "collect_local_app_jars", "collect_runtime_classpath", "quarkus_extension_deployment_classpath_aspect", "write_runfiles_paths_file")
load("//quarkus/private:coverage_transition.bzl", "disable_coverage_transition", "single_transitioned_target")
load("//quarkus/private:quarkus_dev_services.bzl", "QuarkusDevServicesInfo")
load("//quarkus/private:model_assembly.bzl", "application_model_parts", "assemble_model_from_parts", "plan_test_session")
load("//quarkus/private:versions.bzl", "DEFAULT_NATIVE_BUILDER_IMAGE")

QuarkusContinuousTestInfo = provider(
    doc = """What a quarkus_test brings to its application's continuous testing in dev mode.

Dev mode runs the tests inside the application's own JVM, so their model, environment, data and
JVM flags become the dev target's.""",
    fields = {
        "build_properties": "Dict of the test's declared test-augmentation properties.",
        "environment_exports": "Dict of each environment variable to the shell line exporting it, a runfiles path made absolute under ${WORKSPACE_DIR}.",
        "jvm_flags": "List of the test JVM's flags.",
        "label": "The test target.",
        "model_parts": "The parts of the test's TEST model (model_assembly.application_model_parts).",
        "runfiles": "Runfiles of the test's data.",
        "test_classes": "Fully-qualified test classes the test selects.",
        "test_packages": "Packages the test selects, with their subpackages.",
    },
)

QuarkusTestModelInfo = provider(
    doc = """The TEST model a suite's quarkus_test targets share (quarkus_test_model).

Every test of the same deps would assemble the same model; the suite assembles it once, with the
resident runtime's files the tests share.""",
    fields = {
        "deps": "Labels of the deps the model is assembled from, in order.",
        "model": "The model file.",
        "runtime": "The resident runtime's shared files (`key_entries`, `staged_file_digests`, " +
                   "`dev_module_digests`, `runtime_class_path`), or None without reuse_runtime.",
        "test_application": "Label of the application under test, or None.",
    },
)

def regex_escape_class_name(class_name):
    return class_name.replace("\\", "\\\\").replace(".", "\\.").replace("$", "\\$")

def _build_test_args(test_packages, test_classes, fail_if_no_tests, fail_fast, integration = False):
    """Builds JUnit ConsoleLauncher CLI arguments."""
    args = ["execute"]
    if fail_if_no_tests:
        args.append("--fail-if-no-tests")
    if fail_fast:
        args.append("--fail-fast")
    for pkg in test_packages:
        args.append("--select-package=" + pkg)
    for cls in test_classes:
        args.append("--select-class=" + cls)
    if integration:
        include_patterns = [".*IT$"] + ["^" + regex_escape_class_name(cls) + "$" for cls in test_classes]
        args.append("--include-classname=(" + "|".join(include_patterns) + ")")
    else:
        args.append("--exclude-classname=.*IT$")
    return " ".join(args)

def _quarkus_jacoco_present(integration, jacoco_dep_present):
    """Whether the launcher should let quarkus-jacoco write its own report.

    Independent of `--collect_code_coverage`: the launcher itself sets
    `quarkus.jacoco.enabled=false` when Bazel coverage runs, so gating on
    coverage here would make the report unreachable in both modes.
    """
    return not integration and jacoco_dep_present

def _build_property_system_properties(build_properties):
    """Returns the `-Dkey=value` JVM flags of the declared build properties, sorted by key.

    The JVM splits `-Dkey=value` on the first `=` and offers no key escaping,
    so keys containing `=` must be rejected.
    """
    validate_build_property_keys(build_properties)
    return ["-D{}={}".format(key, build_properties[key]) for key in sorted(build_properties)]

def _build_property_jvm_flags(build_properties):
    """Returns shell-safe JVM flags for the test-time Quarkus bootstrap.

    `shell.quote` preserves each complete flag as one argv element.
    """
    return [shell.quote(flag) for flag in _build_property_system_properties(build_properties)]

# The test JVM's own flags, which the declared build properties and the test's flags follow, as the
# direct launcher orders them. QuarkusAugmentor reports each augmentation's duration at debug level
# outside production mode: its category is raised so the log times every one. Quarkus finds a test
# class's application classes by mapping its class directory's path (PathTestHelper); a test
# classes directory is a `.quarkus-classes` directory, as each library's canonical class directory
# is, and holds the tests' classes alone.
_TEST_JVM_FLAGS = [
    "-XX:+UseCompactObjectHeaders",
    "--enable-preview",
    "-Djava.util.logging.manager=org.jboss.logmanager.LogManager",
    "-Dquarkus.log.category.\"io.quarkus.deployment.QuarkusAugmentor\".level=DEBUG",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED",
    "-Dplatform.quarkus.native.builder-image=" + DEFAULT_NATIVE_BUILDER_IMAGE,
    "-Dquarkus.package.jar.type=fast-jar",
    "-DTEST_TO_MAIN_MAPPINGS=.quarkus-classes:.quarkus-classes",
]

QuarkusTestClassesDirectoryInfo = provider(
    doc = "One class directory holding the classes of a suite's test libraries.",
    fields = {
        "directory": "The directory, a `.quarkus-classes` tree artifact.",
        "test_libraries": "The labels of the test libraries whose classes it holds.",
    },
)

_COPY_TO_DIRECTORY_TOOLCHAIN_TYPE = "@bazel_lib//lib:copy_to_directory_toolchain_type"

def _single_class_directory(rule_name, dep):
    """The one canonical class directory the model describes `dep` by."""
    directories = dep[QuarkusBazelTargetGraphInfo].workspace_outputs if QuarkusBazelTargetGraphInfo in dep else []
    if len(directories) != 1:
        fail("quarkus_test rule '{}': the test library {} has no single class directory".format(rule_name, dep.label))
    return directories[0]

def _test_classes(ctx):
    """The directory the test JVM reads the tests' classes from, and the libraries it holds.

    Quarkus indexes one test class directory for every application it augments (AppMakerHelper),
    as Maven's `target/test-classes` holds a module's every test class: the test JVM reads them from
    `test_classes_directory`, or, for a test of one library, from that library's class directory.

    Returns:
        A struct with `directory` and `test_libraries` (labels), or None for a test that names no
        test classes directory and has several deps.
    """
    if ctx.attr.test_classes_directory:
        info = ctx.attr.test_classes_directory[QuarkusTestClassesDirectoryInfo]
        dep_labels = [dep.label for dep in ctx.attr.deps]
        missing = [str(label) for label in info.test_libraries if label not in dep_labels]
        if missing:
            fail("quarkus_test rule '{}': test_classes_directory holds test libraries that are not deps: {}".format(ctx.label.name, missing))
        return struct(directory = info.directory, test_libraries = info.test_libraries)
    if len(ctx.attr.deps) == 1:
        dep = ctx.attr.deps[0]
        return struct(directory = _single_class_directory(ctx.label.name, dep), test_libraries = [dep.label])
    return None

def _repository_relative_path(file):
    """The path of `file` below its repository's root, as copy_to_directory roots it."""
    if file.short_path.startswith("../"):
        return file.short_path.split("/", 2)[2]
    return file.short_path

def _quarkus_test_classes_directory_impl(ctx):
    directory = ctx.actions.declare_directory(ctx.label.name + ".quarkus-classes")
    class_directories = [_single_class_directory(ctx.label.name, library) for library in ctx.attr.test_libraries]

    # Two libraries holding a file at one path is a failure (allow_overwrites is off), so the
    # directory holds each library's classes exactly.
    copy_to_directory_bin_action(
        ctx,
        name = ctx.label.name,
        dst = directory,
        copy_to_directory_bin = ctx.toolchains[_COPY_TO_DIRECTORY_TOOLCHAIN_TYPE].copy_to_directory_info.bin,
        files = class_directories,
        root_paths = [_repository_relative_path(class_directory) for class_directory in class_directories],
        include_external_repositories = ["**"],
    )
    return [
        DefaultInfo(files = depset([directory])),
        QuarkusTestClassesDirectoryInfo(
            directory = directory,
            test_libraries = [library.label for library in ctx.attr.test_libraries],
        ),
    ]

quarkus_test_classes_directory = rule(
    implementation = _quarkus_test_classes_directory_impl,
    doc = """\
Merges the class directories of a suite's test libraries into one, which every quarkus_test of the
suite reads its tests' classes from (`test_classes_directory`).

Quarkus augments a test application over one test class directory, as Maven's `target/test-classes`
holds a module's every test class. A Bazel action builds it; no test copies a file.""",
    attrs = {
        "test_libraries": attr.label_list(
            mandatory = True,
            providers = [JavaInfo],
            aspects = [quarkus_application_model_aspect],
            doc = "The suite's test libraries, each with one class directory.",
        ),
    },
    toolchains = [_COPY_TO_DIRECTORY_TOOLCHAIN_TYPE],
)

_TEST_RUNTIME_JVM_FLAGS = [
    "-XX:+UseCompactObjectHeaders",
    "--enable-preview",
    "-Djava.util.logging.manager=org.jboss.logmanager.LogManager",
    "-Dquarkus.log.category.\"io.quarkus.deployment.QuarkusAugmentor\".level=DEBUG",
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED",
    "-Dplatform.quarkus.native.builder-image=" + DEFAULT_NATIVE_BUILDER_IMAGE,
    "-Dquarkus.package.jar.type=fast-jar",
]

def _runfiles_input_lines(files, symlink_entries = []):
    """Returns each file's `<short path>\\t<F: or D:><exec path>` line, in depset order.

    `symlink_entries` are `(short path, file)` pairs of runfiles placed at a path other than the
    file's own: a root symlink at runfiles path `P` has the short path `../P`, as another
    repository's file does, and a workspace symlink at `P` has `P`.
    """
    return "\n".join([
        short_path + "\t" + ("D:" if file.is_directory else "F:") + file.path
        for short_path, file in [(file.short_path, file) for file in files] + symlink_entries
    ]) + "\n"

def _runfiles_symlink_entries(runfiles):
    """The `(short path, file)` pairs of `runfiles`' root symlinks and workspace symlinks."""
    return [("../" + entry.path, entry.target_file) for entry in runfiles.root_symlinks.to_list()] + [
        (entry.path, entry.target_file)
        for entry in runfiles.symlinks.to_list()
    ]

def _integration_version_error(rule_name, test_version, app_label, app_version):
    if test_version == app_version:
        return ""
    return "quarkus_integration_test rule '{}' uses Quarkus {}, but app '{}' was built with Quarkus {}".format(
        rule_name,
        test_version,
        app_label,
        app_version,
    )

def _integration_artifact(ctx):
    app = single_transitioned_target(ctx.attr.app)
    if QuarkusAppInfo in app:
        info = app[QuarkusAppInfo]
        artifact_type = "jar"
        artifact = info.output_dir
        artifact_path = artifact.short_path + "/" + info.runner_path
        quarkus_version = info.quarkus_version
    elif QuarkusNativeInfo in app:
        info = app[QuarkusNativeInfo]
        artifact_type = "native"
        artifact = info.binary
        artifact_path = artifact.short_path
        quarkus_version = info.quarkus_version
    else:
        fail("quarkus_integration_test rule '{}' requires 'app' to provide QuarkusAppInfo or QuarkusNativeInfo".format(ctx.label.name))

    version_error = _integration_version_error(
        ctx.label.name,
        ctx.attr.quarkus_version,
        app.label,
        quarkus_version,
    )
    if version_error:
        fail(version_error)

    return struct(
        artifact = artifact,
        artifact_path = artifact_path,
        artifact_type = artifact_type,
    )

def _canonical_dep_classes(ctx, test_classes):
    """Presents each direct local dep by the class directory the model names for it.

    Quarkus decides what counts as a test class by comparing the classpath
    element a class came from against the test location the model supplies:

        return cpe.isRuntime() && testLocation.equals(cpe.getRoot());

    (`PathTestHelper.isTestClass`, which `TestBuildChainFunction` turns into the
    `TestClassPredicateBuildItem` that ArC uses as a bean-removal exclusion.)
    `testLocation` is the workspace module's test source output --
    `<target>.quarkus-classes`, the directory the aspect merges a target's jars
    into -- so a classpath built from those jars can never equal it, and two
    things go wrong silently: a target compiled from more than one language
    (rules_scala emits a mixed target's Java sources into `<name>_java.jar`
    beside `<name>.jar`) has half its classes outside the application, and no
    bean declared in the test sources is exempt from unused-bean removal, so one
    reachable only through `Arc.container().select(...)` is dropped.

    A test library's classes are presented by the test classes directory instead,
    where the test JVM reads them (`_test_classes`): the first such library's jar
    becomes that directory, and the others' are dropped.

    Args:
        ctx: Rule context.
        test_classes: The test JVM's test classes (`_test_classes`), or None.

    Returns:
        A struct with `files` (the substituted directories, for runfiles),
        `replace` (a target's first output jar path mapped to its directories)
        and `drop` (the remaining output jar paths).
    """
    files = []
    replace = {}
    drop = {}
    test_classes_presented = False
    for dep in ctx.attr.deps:
        if JavaInfo not in dep or dep.label.workspace_name:
            continue
        if QuarkusBazelTargetGraphInfo not in dep:
            continue
        directories = dep[QuarkusBazelTargetGraphInfo].workspace_outputs
        output_jars = dep[JavaInfo].runtime_output_jars
        if not directories or not output_jars:
            continue
        files.extend(directories)
        if test_classes and dep.label in test_classes.test_libraries:
            if test_classes_presented:
                drop[output_jars[0].path] = True
            else:
                replace[output_jars[0].path] = [test_classes.directory]
                test_classes_presented = True
        else:
            replace[output_jars[0].path] = directories
        for jar in output_jars[1:]:
            drop[jar.path] = True
    return struct(files = files, replace = replace, drop = drop)

def _canonical(entries, canonical):
    """Substitutes canonical class directories into a classpath, in place and in order."""
    substituted = []
    for entry in entries:
        if entry.path in canonical.drop:
            continue
        if entry.path in canonical.replace:
            substituted.extend(canonical.replace[entry.path])
        else:
            substituted.append(entry)
    return substituted

def _write_artifact_paths_file(ctx, files, replacements = {}):
    """Writes each model artifact's exec path beside its runfiles path, tab-separated.

    The model names its artifacts by exec path (model_assembly.bzl writes `File.path`),
    while the test runs from its runfiles tree. On the machine that built it the tree
    links into the exec root, so those paths resolve; on a remote executor the tree
    holds the files themselves and nothing is at the exec paths. The launcher turns the
    second column into absolute runfiles paths and the quarkifier reads each artifact
    there (`--artifact-paths-file`).

    Args:
        ctx: Rule context.
        files: Depset of every File the model may name.
        replacements: Runtime replacement artifacts keyed by original exec path.

    Returns:
        The declared output File.
    """
    output = ctx.actions.declare_file(ctx.label.name + "_artifact_paths.txt")
    lines = [file.path + "\t" + replacements.get(file.path, file).short_path for file in files.to_list()]
    ctx.actions.write(output = output, content = "\n".join(lines) + "\n")
    return output

def resolve_maven_artifact_replacements(artifacts, runtime_classpath, maven_artifacts):
    """Reuses runtime JARs for deployment/conditional catalog copies of the same Maven artifact.

    The aspect supplies full Maven repository paths from declared coordinates, including
    version, classifier and type. A filename match alone cannot establish artifact identity.
    """
    runtime_paths = {file.path: True for file in runtime_classpath}
    runtime_by_coordinate = {}
    for coordinate_path, file in maven_artifacts:
        if file.path not in runtime_paths:
            continue
        previous = runtime_by_coordinate.get(coordinate_path)
        if previous != None and previous.path != file.path:
            fail("Multiple runtime files for Maven artifact {}: {} and {}".format(coordinate_path, previous.path, file.path))
        runtime_by_coordinate[coordinate_path] = file
    replacements = {}
    for file in artifacts:
        for marker in ["/deployment/jars/", "/conditional/jars/"]:
            if marker in file.path:
                replacement = runtime_by_coordinate.get(file.path.split(marker, 1)[1])
                if replacement != None:
                    replacements[file.path] = replacement
                break
    return replacements

def _test_environment(ctx, workspace_variable = "WORKSPACE_DIR"):
    """The declared environment, and shell lines exporting it with absolute runfiles paths.

    A `$(rootpath <label>)` or `$(location <label>)` of a `data` label in a value is that label's
    runfiles path. Bazel exports it relative to the runfiles tree, where a test starts, but the
    test JVM runs from a project directory of its own, so the launcher exports each such value
    again with every path made absolute. Other expressions are refused.

    Args:
        ctx: the test's rule context.
        workspace_variable: the launcher's variable naming the workspace directory the paths are
            made absolute under.

    Returns:
        The environment, the export lines of its values that name runfiles, and every variable's
        export line by name.
    """
    environment = {}
    exports = []
    exports_by_name = {}
    for name, value in ctx.attr.env.items():
        if "$(" not in value:
            environment[name] = value
            exports_by_name[name] = "export {}={}".format(name, shell.quote(value))
            continue
        parts = value.split("$(")
        words = [shell.quote(parts[0])]
        for part in parts[1:]:
            end = part.find(")")
            expression = part[:end]
            if end < 0 or not (expression.startswith("rootpath ") or expression.startswith("location ")):
                fail("env '{}' of '{}': only `$(rootpath <label>)` and `$(location <label>)` of `data` labels are expanded".format(name, ctx.label))
            path = ctx.expand_location("$(" + expression + ")", ctx.attr.data)
            words.append('"${' + workspace_variable + '}"/' + shell.quote(path))
            words.append(shell.quote(part[end + 1:]))
        environment[name] = ctx.expand_location(value, ctx.attr.data)
        exports.append("export {}={}".format(name, "".join(words)))
        exports_by_name[name] = exports[-1]
    return environment, exports, exports_by_name

def _model_inputs(ctx):
    """What the TEST model of `ctx`'s deps is assembled from, and every file the model may name.

    Returns:
        A struct of the model's `parts`, its `runtime_classpath` and `conditional_classpath`, its
        `artifacts`, and the `artifact_replacements` of catalog copies by their runtime jars.
    """
    runtime_classpath = collect_runtime_classpath(ctx.attr.deps + ctx.attr.model_private_deps)
    conditional_classpath = collect_runtime_classpath([single_transitioned_target(ctx.attr.conditional_deps)])
    deploy_classpath = collect_deployment_classpath(single_transitioned_target(ctx.attr.deployment_deps), ctx.attr.deps)
    parts = application_model_parts(ctx.attr.deps, runtime_classpath, deploy_classpath, [dep.label for dep in ctx.attr.model_private_deps])
    artifacts = depset(
        direct = ctx.files.deployment_artifacts + _canonical_dep_classes(ctx, None).files,
        transitive = [parts.model_artifacts, runtime_classpath, conditional_classpath, deploy_classpath],
    )
    maven_artifacts = depset(transitive = [
        dep[QuarkusBazelTargetGraphInfo].maven_artifacts
        for dep in ctx.attr.deps
        if QuarkusBazelTargetGraphInfo in dep
    ])
    return struct(
        parts = parts,
        runtime_classpath = runtime_classpath,
        conditional_classpath = conditional_classpath,
        artifacts = artifacts,
        artifact_replacements = resolve_maven_artifact_replacements(
            artifacts.to_list(),
            runtime_classpath.to_list(),
            maven_artifacts.to_list(),
        ),
    )

def _assemble_test_model(ctx, inputs, application_name, test_application, resident):
    """Assembles the TEST model of `ctx`'s deps and, for a resident runtime, its suite files.

    The suite files are what every test of the deps shares of its resident runtime: the runtime
    key's entries for its JDK, worker and system class path, the digests of the files it stages for
    them and for the model's artifacts, the digests of the dev modules' files, and its system class
    path. Each test adds its own JVM configuration and data (`model_assembly.plan_test_session`).
    The key a test computes covers what its runtime's JVM keeps and names no suite.

    Args:
        ctx: Rule context of a quarkus_test or quarkus_test_model.
        inputs: The model's inputs (`_model_inputs`).
        application_name: The model's application name.
        test_application: The application under test, or None.
        resident: Whether to write the resident runtime's suite files.

    Returns:
        A struct of the `model` and the `runtime` suite files (`key_entries`, `staged_file_digests`,
        `dev_module_digests`, `runtime_class_path`), or None for `runtime` without `resident`.
    """
    model = ctx.actions.declare_file(ctx.label.name + ".quarkus-bazel-model-v1.json")
    runtime = None
    runtime_key = None
    if resident:
        if not ctx.file.guest_test_worker or not ctx.attr.core_deployment_deps:
            fail("reuse_runtime requires the worker and core deployment closure supplied by quarkus_test")
        java_runtime = ctx.attr._java_runtime[java_common.JavaRuntimeInfo]

        # The resident test-mode runtime's JVM runs the dev jar's classpath: the core deployment
        # closure, then the model's parent-first runtime artifacts (TestRuntimeSession).
        core_deployment_classpath = collect_runtime_classpath([ctx.attr.core_deployment_deps])

        # What the runtime reads from its runfiles besides the model's artifacts, the jars of its
        # system class path, which model assembly adds, and each test's data: its JDK and its
        # worker. The Quarkifier and the reports helper run from the action's own runfiles, so
        # they are not staged.
        worker_inputs = depset([ctx.file.guest_test_worker], transitive = [java_runtime.files])
        model_candidates = ctx.actions.declare_file(ctx.label.name + ".runtime-model-artifacts.txt")
        ctx.actions.write(model_candidates, "\n".join([
            file.path + "\t" + inputs.artifact_replacements.get(file.path, file).short_path + "=" + ("D:" if file.is_directory else "F:") + inputs.artifact_replacements.get(file.path, file).path
            for file in inputs.artifacts.to_list()
        ]) + "\n")

        # The key entries every test of the deps shares: its runtime's JDK, worker and system
        # classpath. Model assembly adds the classpath's model artifacts to these entries.
        key_inputs = ctx.actions.declare_file(ctx.label.name + ".runtime-key-inputs.txt")
        ctx.actions.write(key_inputs, _runfiles_input_lines(java_runtime.files.to_list() + [ctx.file.guest_test_worker]))
        core_deployment_classpath_inputs = ctx.actions.declare_file(ctx.label.name + ".runtime-core-deployment-classpath.txt")
        ctx.actions.write(core_deployment_classpath_inputs, _runfiles_input_lines(core_deployment_classpath.to_list()))
        staged_inputs = ctx.actions.declare_file(ctx.label.name + ".runtime-staged-inputs.txt")
        ctx.actions.write(staged_inputs, _runfiles_input_lines(worker_inputs.to_list()))
        runtime = struct(
            # The key's entries every test of the deps shares; each test's key adds its
            # configuration to them.
            key_entries = ctx.actions.declare_file(ctx.label.name + ".runtime-key-entries.txt"),
            # The runfiles path and digest of each file the suite's runtime reads from its
            # runfiles: what they are synchronized to before each action's request.
            staged_file_digests = ctx.actions.declare_file(ctx.label.name + ".suite-runtime-staged-file-digests.txt"),
            # Bazel's digest of every dev module file: the session's generations compare these.
            dev_module_digests = ctx.actions.declare_file(ctx.label.name + ".dev-module-digests.txt"),
            # The runfiles path of each jar of the runtime's system class path, in class path
            # order: the runtime jar's Class-Path, as model assembly computes it for the key.
            runtime_class_path = ctx.actions.declare_file(ctx.label.name + ".runtime-class-path.txt"),
        )
        runtime_key = struct(
            output = runtime.key_entries,
            staged_file_digests = runtime.staged_file_digests,
            dev_module_digests = runtime.dev_module_digests,
            runtime_class_path = runtime.runtime_class_path,
            key_inputs = key_inputs,
            core_deployment_classpath = core_deployment_classpath_inputs,
            staged_inputs = staged_inputs,
            model_inputs = model_candidates,
            inputs = depset([key_inputs, core_deployment_classpath_inputs, staged_inputs, model_candidates], transitive = [worker_inputs, core_deployment_classpath, inputs.artifacts]),
        )
    assemble_model_from_parts(
        ctx,
        ctx.label.name,
        inputs.parts,
        inputs.conditional_classpath,
        "test",
        application_name = application_name,
        test_application = model_root_ids([test_application])[0] if test_application else None,
        output = model,
        runtime_key = runtime_key,
    )
    return struct(model = model, runtime = runtime)

def _suite_model(ctx, inputs, application_name, test_application, resident):
    """The TEST model the test runs, its suite's `test_model` or one assembled for the test alone."""
    if not ctx.attr.test_model:
        return _assemble_test_model(ctx, inputs, application_name, test_application, resident)
    info = ctx.attr.test_model[QuarkusTestModelInfo]
    if info.deps != [dep.label for dep in ctx.attr.deps]:
        fail("quarkus_test rule '{}': test_model {} was assembled from other deps".format(ctx.label.name, ctx.attr.test_model.label))
    if info.test_application != (test_application.label if test_application else None):
        fail("quarkus_test rule '{}': test_model {} tests another application".format(ctx.label.name, ctx.attr.test_model.label))
    if resident and not info.runtime:
        fail("quarkus_test rule '{}': reuse_runtime requires a test_model with reuse_runtime".format(ctx.label.name))
    return info

def _test_impl(ctx, integration):
    if not ctx.attr.deps:
        rule_name = "quarkus_integration_test" if integration else "quarkus_test"
        fail("{} rule '{}' requires at least one dependency in 'deps'".format(rule_name, ctx.label.name))

    inputs = _model_inputs(ctx)
    runtime_classpath = inputs.runtime_classpath
    model_parts = inputs.parts
    test_application = getattr(ctx.attr, "test_application", None)
    coverage_enabled = ctx.configuration.coverage_enabled and not integration

    # An in-process Quarkus test runs in a JUnit launcher session in its own JVM
    # (test_worker_launcher), or in a resident test-mode runtime; coverage and integration tests
    # run the direct launcher.
    resident_mode = not integration and not coverage_enabled and ctx.attr.reuse_runtime
    test_mode = not integration and not coverage_enabled and not resident_mode
    test_classes = _test_classes(ctx) if test_mode else None
    if test_mode and not test_classes:
        fail("quarkus_test rule '{}': a test of several deps names its test_classes_directory, the class directory of its test libraries".format(ctx.label.name))
    if test_mode or resident_mode:
        application_name = (test_application or ctx.attr.deps[0]).label.name
        suite = _suite_model(ctx, inputs, application_name, test_application, resident_mode)
    else:
        application_name = ctx.label.name
        suite = _assemble_test_model(ctx, inputs, application_name, test_application, False)
    model = suite.model

    # Runtime classpath (for both JUnit -cp and quarkifier --application-classpath)
    # and the user-built jars used for test discovery and test-time model path
    # resolution. The serialized ApplicationModel already supplies Quarkus's
    # application roots; these jars must not be added to OUTPUT_SOURCES_DIR or
    # every workspace class is indexed twice.
    # Extension runtime jars are excluded from direct_jars because they are not
    # local application outputs.
    canonical = _canonical_dep_classes(ctx, test_classes)
    cp_file = write_runfiles_paths_file(ctx, "_cp.txt", _canonical(runtime_classpath.to_list(), canonical), ":")
    declared_build_properties = ctx.attr.build_properties if not integration else {}
    ext_rt_jars = collect_extension_runtime_jars(ctx.attr.deps)
    direct_jars_file = write_runfiles_paths_file(ctx, "_direct_jars.txt", _canonical(collect_local_app_jars(ctx.attr.deps, runtime_classpath, ext_rt_jars), canonical), ",")
    model_artifacts = inputs.artifacts
    artifact_replacements = inputs.artifact_replacements
    artifact_paths_file = _write_artifact_paths_file(ctx, model_artifacts, artifact_replacements)
    runtime_model_artifacts = depset([
        artifact_replacements.get(file.path, file)
        for file in model_artifacts.to_list()
    ])

    tool_jar = ctx.file.quarkifier_tool
    java_runtime = ctx.attr._java_runtime[java_common.JavaRuntimeInfo]
    if (test_mode or resident_mode) and (ctx.attr.test_packages or not ctx.attr.test_classes):
        fail("quarkus_test rule '{}': the test JVM selects the classes test_classes names, not packages".format(ctx.label.name))
    coverage_jars_file = None
    coverage_files = []
    coverage_runfiles = None
    coverage_reporter_path = ""
    jacoco_runner_path = ""
    if coverage_enabled:
        coverage_jars_file = write_runfiles_paths_file(ctx, "_coverage_jars.txt", collect_local_app_jars(ctx.attr.deps, runtime_classpath), ",")
        coverage_reporter = ctx.attr._coverage_reporter[DefaultInfo]
        coverage_reporter_path = coverage_reporter.files_to_run.executable.short_path
        coverage_runfiles = coverage_reporter.default_runfiles
        jacoco_runner = ctx.attr._jacoco_runner[JavaInfo].runtime_output_jars[0]
        jacoco_runner_path = jacoco_runner.short_path
        coverage_files.append(jacoco_runner)

    integration_artifact = _integration_artifact(ctx) if integration else None
    environment, runfiles_env, environment_exports = _test_environment(ctx)
    dev_services = ctx.attr.dev_services[QuarkusDevServicesInfo] if ctx.attr.dev_services else None
    dev_services_script = dev_services.script_runfiles_path if dev_services else ""
    launcher = ctx.actions.declare_file(ctx.label.name + "_test.sh")
    ctx.actions.expand_template(
        template = ctx.file._launcher_template,
        output = launcher,
        substitutions = {
            "%{app_name}": application_name,
            "%{artifact_paths_file}": artifact_paths_file.short_path,
            "%{artifact_path}": integration_artifact.artifact_path if integration else "",
            "%{artifact_type}": integration_artifact.artifact_type if integration else "",
            "%{build_property_jvm_flags}": " ".join(_build_property_jvm_flags(declared_build_properties)),
            "%{classpath_file}": cp_file.short_path,
            "%{coverage_enabled}": "true" if coverage_enabled else "false",
            "%{coverage_jars_file}": coverage_jars_file.short_path if coverage_jars_file else "",
            "%{coverage_reporter}": coverage_reporter_path,
            "%{dev_services_script}": dev_services_script,
            "%{direct_jars_file}": direct_jars_file.short_path,
            "%{java_home}": java_runtime.java_home_runfiles_path,
            "%{jvm_flags}": " ".join([shell.quote(f) for f in ctx.attr.jvm_flags]),
            "%{model_file}": model.short_path,
            "%{jacoco_runner}": jacoco_runner_path,
            "%{quarkus_jacoco_present}": "true" if _quarkus_jacoco_present(integration, has_maven_artifact(ctx.attr.deps, "io.quarkus", "quarkus-jacoco")) else "false",
            "%{runfiles_env}": "\n".join(runfiles_env),
            "%{test_args}": _build_test_args(ctx.attr.test_packages, ctx.attr.test_classes, ctx.attr.fail_if_no_tests, ctx.attr.fail_fast, integration),
            "%{test_kind}": "integration" if integration else "quarkus",
            "%{tool_jar}": tool_jar.short_path,
            "%{workspace}": ctx.workspace_name,
            "%{reports_helper}": ctx.file._reports_helper.short_path,
        },
        is_executable = True,
    )

    direct_runfiles = [cp_file, direct_jars_file, artifact_paths_file, model, ctx.file._reports_helper, tool_jar] + coverage_files
    if coverage_jars_file:
        direct_runfiles.append(coverage_jars_file)
    if integration:
        direct_runfiles.append(integration_artifact.artifact)
    runfiles = ctx.runfiles(
        files = direct_runfiles,
        transitive_files = depset(transitive = [java_runtime.files, runtime_model_artifacts]),
    )
    if coverage_runfiles:
        runfiles = runfiles.merge(coverage_runfiles)
    if dev_services:
        runfiles = runfiles.merge(dev_services.runfiles)
    data_runfiles = ctx.runfiles().merge_all([
        ctx.runfiles(transitive_files = data[DefaultInfo].files).merge(data[DefaultInfo].default_runfiles)
        for data in ctx.attr.data
    ])
    runfiles = runfiles.merge(data_runfiles)

    if resident_mode:
        # The resident test-mode runtime's JVM runs the dev jar's classpath: the core deployment
        # closure, then the model's parent-first runtime artifacts (TestRuntimeSession).
        core_deployment_classpath = collect_runtime_classpath([ctx.attr.core_deployment_deps])
        build_properties_file = write_build_properties(ctx, declared_build_properties)
        runtime_jvm_flags = _TEST_RUNTIME_JVM_FLAGS + _build_property_system_properties(declared_build_properties) + ctx.attr.jvm_flags

        # The test's key adds what its runtime's JVM keeps of the test alone to the suite's: its
        # flags. The configuration is covered by the key but is no runfile, so nothing stages it.
        configuration = ctx.actions.declare_file(ctx.label.name + ".runtime-configuration.json")
        ctx.actions.write(configuration, json.encode({
            "javaExecutable": java_runtime.java_executable_runfiles_path,
            "jvmFlags": runtime_jvm_flags,
        }))

        # What the runtime reads from the test's runfiles besides its suite's staged files: the
        # test's data, including the data's symlinked runfiles (a rules_img loader's image blobs
        # are root symlinks).
        data_symlink_entries = _runfiles_symlink_entries(data_runfiles)
        data_inputs = ctx.actions.declare_file(ctx.label.name + ".runtime-data-inputs.txt")
        ctx.actions.write(data_inputs, _runfiles_input_lines(data_runfiles.files.to_list(), data_symlink_entries))

        # The test's runtime key and staged file digests, and its session's structure identity and
        # dev modules, so an action whose session the runtime already runs reads no application
        # model (TestSessionPlan).
        session = plan_test_session(
            ctx,
            ctx.label.name,
            model,
            suite.runtime,
            configuration,
            data_inputs,
            depset([file for _, file in data_symlink_entries], transitive = [data_runfiles.files]),
            ctx.attr.test_classes,
        )
        identity = session.key
        staged_file_digests = session.staged_file_digests
        test_session_plan = session.test_session_plan
        dev_module_digests = suite.runtime.dev_module_digests
        runtime_class_path = suite.runtime.runtime_class_path
        runfiles = runfiles.merge(ctx.runfiles(
            files = [identity, staged_file_digests, dev_module_digests, test_session_plan, runtime_class_path, build_properties_file, ctx.file.guest_test_worker],
            transitive_files = core_deployment_classpath,
        ))

        worker_launcher = ctx.actions.declare_file(ctx.label.name + "_worker_test.sh")
        ctx.actions.expand_template(
            template = ctx.file._resident_launcher_template,
            output = worker_launcher,
            is_executable = True,
            substitutions = {
                "%{dev_services_script}": dev_services_script,
                "%{app_name}": application_name,
                "%{artifact_paths_file}": artifact_paths_file.short_path,
                "%{build_properties_file}": build_properties_file.short_path,
                "%{dev_module_digests}": dev_module_digests.short_path,
                "%{identity}": identity.short_path,
                "%{java_home}": java_runtime.java_home_runfiles_path,
                "%{model_file}": model.short_path,
                "%{reports_helper}": ctx.file._reports_helper.short_path,
                "%{runfiles_env}": "\n".join(_test_environment(ctx, "RETAINED_WORKSPACE_DIR")[1]),
                "%{runtime_class_path}": runtime_class_path.short_path,
                "%{runtime_jvm_flags}": " ".join([shell.quote(flag) for flag in runtime_jvm_flags]),
                "%{runtime_staged_file_digests}": staged_file_digests.short_path,
                "%{test_session_plan}": test_session_plan.short_path,
                "%{test_selection}": shell.quote(",".join(ctx.attr.test_classes)),
                "%{tool_jar}": tool_jar.short_path,
                "%{worker_jar}": ctx.file.guest_test_worker.short_path,
                "%{workspace}": ctx.workspace_name,
            },
        )
        launcher = worker_launcher


    if test_mode:
        if not ctx.file.test_jvm_entry_point:
            fail("quarkus_test rule '{}': the test JVM requires the entry point supplied by quarkus_test".format(ctx.label.name))
        test_jvm_flags = _TEST_JVM_FLAGS + _build_property_system_properties(declared_build_properties) + ctx.attr.jvm_flags
        runfiles = runfiles.merge(ctx.runfiles(files = [ctx.file.test_jvm_entry_point, test_classes.directory]))

        worker_launcher = ctx.actions.declare_file(ctx.label.name + "_worker_test.sh")
        ctx.actions.expand_template(
            template = ctx.file._worker_launcher_template,
            output = worker_launcher,
            is_executable = True,
            substitutions = {
                "%{artifact_paths_file}": artifact_paths_file.short_path,
                "%{class_path_file}": cp_file.short_path,
                "%{dev_services_script}": dev_services_script,
                "%{fail_fast}": "true" if ctx.attr.fail_fast else "false",
                "%{fail_if_no_tests}": "true" if ctx.attr.fail_if_no_tests else "false",
                "%{java_home}": java_runtime.java_home_runfiles_path,
                "%{model_file}": model.short_path,
                "%{reports_helper}": ctx.file._reports_helper.short_path,
                "%{runfiles_env}": "\n".join(runfiles_env),
                "%{test_jvm_flags}": " ".join([shell.quote(flag) for flag in test_jvm_flags]),
                "%{test_classes_directory}": test_classes.directory.short_path,
                "%{test_jvm_entry_point_jar}": ctx.file.test_jvm_entry_point.short_path,
                "%{test_selection}": shell.quote(",".join(ctx.attr.test_classes)),
                "%{tool_jar}": tool_jar.short_path,
                "%{workspace}": ctx.workspace_name,
            },
        )
        launcher = worker_launcher

    providers = [
        DefaultInfo(executable = launcher, runfiles = runfiles),
        OutputGroupInfo(
            quarkus_model = depset([model]),
        ),
        RunEnvironmentInfo(
            environment = environment,
            inherited_environment = [],
        ),
    ]
    if not integration:
        providers.append(QuarkusContinuousTestInfo(
            build_properties = declared_build_properties,
            environment_exports = environment_exports,
            jvm_flags = ctx.attr.jvm_flags,
            label = ctx.label,
            model_parts = model_parts,
            runfiles = data_runfiles,
            test_classes = ctx.attr.test_classes,
            test_packages = ctx.attr.test_packages,
        ))
    return providers

def _quarkus_test_impl(ctx):
    return _test_impl(ctx, False)

def _quarkus_integration_test_impl(ctx):
    return _test_impl(ctx, True)

def _test_attrs(integration = False):
    dependency_cfg = disable_coverage_transition if integration else "target"
    attrs = {
        "reuse_runtime": attr.bool(doc = "Keep a compatible resident Quarkus test-mode JVM for subsequent actions."),
        "guest_test_worker": attr.label(allow_single_file = [".jar"]),
        "core_deployment_deps": attr.label(providers = [JavaInfo]),
        "_resident_launcher_template": attr.label(default = Label("//quarkus/private:resident_test_launcher.sh.tpl"), allow_single_file = True),
        "test_jvm_entry_point": attr.label(
            allow_single_file = [".jar"],
            doc = "The test JVM's entry point, a JUnit Platform launcher session (set by macro).",
        ),
        "dev_services": attr.label(
            providers = [QuarkusDevServicesInfo],
            doc = "The `quarkus_dev_services` the test runs beside. The launcher starts them " +
                  "before the test JVM.",
        ),
        "test_classes_directory": attr.label(
            providers = [QuarkusTestClassesDirectoryInfo],
            doc = "The `quarkus_test_classes_directory` of the test libraries in deps, which the " +
                  "test JVM reads the tests' classes from. A test of one library may omit it.",
        ),
        "_worker_launcher_template": attr.label(default = Label("//quarkus/private:test_worker_launcher.sh.tpl"), allow_single_file = True),
        "_reports_helper": attr.label(default = Label("//quarkus/private:test_reports.sh"), allow_single_file = True),
        "conditional_catalog": attr.label(allow_single_file = [".json"], mandatory = True),
        "data": attr.label_list(
            allow_files = True,
            doc = "Files and executables the test needs at runtime, in its runfiles tree as any test rule's `data`.",
        ),
        "conditional_deps": attr.label(
            mandatory = True,
            providers = [JavaInfo],
            cfg = dependency_cfg,
        ),
        "deployment_deps": attr.label(
            doc = "Resolved Quarkus deployment closure (set by macro).",
            cfg = dependency_cfg,
        ),
        "deployment_catalog": attr.label(
            allow_single_file = [".json"],
            mandatory = True,
            doc = "Internal deployment resolver graph catalog (set by macro).",
        ),
        "deployment_artifacts": attr.label(mandatory = True),
        "env": attr.string_dict(
            doc = "Declared environment variables for the test process. Values are exported by the launcher, so sandboxed browser and native helpers receive them. A `$(rootpath <label>)` or `$(location <label>)` of a `data` label in a value is that label's absolute runfiles path, as the test JVM, which runs from a project directory of its own, needs it.",
        ),
        "platform_catalog": attr.label(
            allow_single_file = [".json"],
            mandatory = True,
            doc = "Internal Quarkus platform metadata catalog (set by macro).",
        ),
        "platform_properties": attr.label(
            mandatory = True,
            doc = "Internal Quarkus platform property files (set by macro).",
        ),
        "deps": attr.label_list(
            mandatory = True,
            cfg = dependency_cfg,
            aspects = [
                quarkus_extension_deployment_classpath_aspect,
                quarkus_application_model_aspect,
            ],
            providers = [JavaInfo],
            doc = "Test java_library targets. Transitive deps (app code, quarkus-junit, etc.) are included automatically.",
        ),
        "fail_fast": attr.bool(
            default = False,
            doc = "Stop the run at its first failed test (JUnit ConsoleLauncher `--fail-fast`): the tests after it do not run.",
        ),
        "fail_if_no_tests": attr.bool(
            default = True,
            doc = "Fail the test if zero tests are discovered/executed. Set to False for targets where an empty test set is acceptable.",
        ),
        "jvm_flags": attr.string_list(
            doc = "JVM flags passed to the java command when running tests.",
        ),
        "model_private_deps": attr.label_list(
            providers = [JavaInfo],
            cfg = dependency_cfg,
            doc = "Internal test compile/launcher dependencies omitted from ApplicationModel semantics.",
        ),
        "quarkifier_tool": attr.label(
            allow_single_file = [".jar"],
            doc = "Quarkifier deploy jar (fat jar with all tool deps bundled).",
        ),
        "runtime_catalog": attr.label(
            allow_single_file = [".json"],
            mandatory = True,
            doc = "Internal runtime resolver graph catalog (set by macro).",
        ),
        "quarkus_version": attr.string(doc = "Quarkus version (set by macro)."),
        "test_classes": attr.string_list(
            doc = "Fully-qualified test class names to run (--select-class).",
        ),
        "test_packages": attr.string_list(
            doc = "Java packages to scan for test classes (--select-package).",
        ),
        "_java_runtime": attr.label(
            default = "@bazel_tools//tools/jdk:current_java_runtime",
        ),
        "_launcher_template": attr.label(
            default = Label("//quarkus/private:test_launcher.sh.tpl"),
            allow_single_file = True,
        ),
    }
    if integration:
        attrs["app"] = attr.label(
            mandatory = True,
            cfg = dependency_cfg,
            providers = [[QuarkusAppInfo], [QuarkusNativeInfo]],
            doc = "Packaged quarkus_app or quarkus_app(native=True) target to launch.",
        )
        attrs["_allowlist_function_transition"] = attr.label(
            default = "@bazel_tools//tools/allowlists/function_transition_allowlist",
        )
    else:
        attrs.update({
            "build_properties": attr.string_dict(
                doc = "Declared test-augmentation properties. These are passed as JVM system properties and therefore remain visible while the test runs.",
            ),
            "test_model": attr.label(
                providers = [QuarkusTestModelInfo],
                doc = "The `quarkus_test_model` of the same deps and test_application, which every " +
                      "test of a suite shares instead of assembling the same model itself. Coverage " +
                      "runs assemble their own.",
            ),
            "test_application": attr.label(
                cfg = dependency_cfg,
                aspects = [quarkus_application_model_aspect],
                providers = [JavaInfo],
                doc = "The application under test, when `deps` holds several test targets' tests: every dep that tests an application must test this one, and all of them become its test sources, as a Gradle or Maven module's test classes share one test source set. Without it, `deps` must identify exactly one test target. Test targets of one application that all carry the same test libraries share one module structure, so a reused runtime runs one after another by hot reload.",
            ),
            "_coverage_reporter": attr.label(
                default = Label("//quarkus/private:bazel_jacoco_reporter"),
                cfg = config.exec(exec_group = "test"),
                executable = True,
            ),
            "_jacoco_runner": attr.label(
                default = "@bazel_tools//tools/jdk:JacocoCoverageRunner",
                providers = [JavaInfo],
            ),
            "_lcov_merger": attr.label(
                default = configuration_field(fragment = "coverage", name = "output_generator"),
                cfg = config.exec(exec_group = "test"),
                executable = True,
            ),
        })
    return attrs

quarkus_test = rule(
    implementation = _quarkus_test_impl,
    test = True,
    provides = [QuarkusContinuousTestInfo],
    exec_groups = {"model_assembly": exec_group()},
    attrs = _test_attrs(),
    doc = """\
Internal rule — use quarkus_test() macro from @rules_quarkus//quarkus:defs.bzl instead.

Runs @QuarkusTest-annotated JUnit 5 tests with full Quarkus augmentation.
At test time, the quarkifier serializes an ApplicationModel from the actual
runfiles jar paths, then QuarkusTestExtension uses it to bootstrap the
application in Mode.TEST.
""",
)

def _quarkus_test_model_impl(ctx):
    if not ctx.attr.deps:
        fail("quarkus_test_model rule '{}' requires at least one dependency in 'deps'".format(ctx.label.name))
    test_application = ctx.attr.test_application
    suite = _assemble_test_model(
        ctx,
        _model_inputs(ctx),
        (test_application or ctx.attr.deps[0]).label.name,
        test_application,
        ctx.attr.reuse_runtime,
    )
    runtime_files = [
        suite.runtime.key_entries,
        suite.runtime.staged_file_digests,
        suite.runtime.dev_module_digests,
        suite.runtime.runtime_class_path,
    ] if suite.runtime else []
    return [
        DefaultInfo(files = depset([suite.model] + runtime_files)),
        QuarkusTestModelInfo(
            deps = [dep.label for dep in ctx.attr.deps],
            model = suite.model,
            runtime = suite.runtime,
            test_application = test_application.label if test_application else None,
        ),
    ]

# What a suite's model is assembled from: the attributes of quarkus_test that model assembly reads.
_TEST_MODEL_ATTRS = [
    "_java_runtime",
    "conditional_catalog",
    "conditional_deps",
    "core_deployment_deps",
    "deployment_artifacts",
    "deployment_catalog",
    "deployment_deps",
    "deps",
    "guest_test_worker",
    "model_private_deps",
    "platform_catalog",
    "platform_properties",
    "quarkifier_tool",
    "quarkus_version",
    "reuse_runtime",
    "runtime_catalog",
    "test_application",
]

quarkus_test_model = rule(
    implementation = _quarkus_test_model_impl,
    exec_groups = {"model_assembly": exec_group()},
    attrs = {name: value for name, value in _test_attrs().items() if name in _TEST_MODEL_ATTRS},
    doc = """\
Internal rule — use quarkus_test_model() from @rules_quarkus//quarkus:defs.bzl instead.

Assembles once the TEST model that the quarkus_test targets of one suite, the same deps and
test_application, share (their `test_model`), with the resident runtime's files they share. Each
test then plans only its own session: the classes it runs, its JVM flags and its data.
""",
)

quarkus_integration_test = rule(
    implementation = _quarkus_integration_test_impl,
    test = True,
    attrs = _test_attrs(integration = True),
    doc = """\
Internal rule — use quarkus_integration_test() from @rules_quarkus//quarkus:defs.bzl.

Runs @QuarkusIntegrationTest-annotated JUnit 5 tests against a packaged Fast
JAR or native executable while retaining Quarkus test resources and Dev
Services through the serialized TEST-mode ApplicationModel.
""",
)

build_test_args_for_test = _build_test_args
integration_version_error_for_test = _integration_version_error
quarkus_jacoco_present_for_test = _quarkus_jacoco_present
build_property_jvm_flags_for_test = _build_property_jvm_flags
