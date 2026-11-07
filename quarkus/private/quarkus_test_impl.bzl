"""Implementation of the quarkus_test and quarkus_integration_test rules.

Runs Quarkus JUnit 5 tests under Bazel by:
1. Assembling the runtime and deployment classpaths
2. At test time, invoking the quarkifier in test mode to serialize an
   ApplicationModel from the actual runfiles jar paths
3. Launching JUnit ConsoleLauncher either with @QuarkusTest's in-process
   bootstrap or with metadata for an @QuarkusIntegrationTest artifact

The two-phase approach (model generation at test time, not build time) ensures
that jar paths in the ApplicationModel match the actual runfiles locations.
"""

load("@bazel_skylib//lib:shell.bzl", "shell")
load("@rules_java//java/common:java_common.bzl", "java_common")
load("@rules_java//java/common:java_info.bzl", "JavaInfo")
load("//quarkus:providers.bzl", "QuarkusAppInfo", "QuarkusNativeInfo")
load("//quarkus/private:application_model_aspect.bzl", "QuarkusBazelTargetGraphInfo", "has_maven_artifact", "model_root_ids", "quarkus_application_model_aspect")
load("//quarkus/private:build_properties.bzl", "validate_build_property_keys", "write_build_properties")
load("//quarkus/private:classpath_utils.bzl", "collect_deployment_classpath", "collect_extension_runtime_jars", "collect_local_app_jars", "collect_runtime_classpath", "quarkus_extension_deployment_classpath_aspect", "write_runfiles_paths_file")
load("//quarkus/private:coverage_transition.bzl", "disable_coverage_transition", "single_transitioned_target")
load("//quarkus/private:model_assembly.bzl", "application_model_parts", "assemble_model_from_parts")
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

# The resident test-mode runtime JVM's own flags, which the declared build properties and the
# test's flags follow, as the direct launcher orders them. QuarkusAugmentor reports each
# augmentation's duration at debug level outside production mode: its category is raised so the
# log times every one.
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
    # QuarkusAugmentor collects build metrics in dev launch mode, the continuous testing runtime's,
    # whenever this is unset, and writes target/build-metrics.json after each augmentation for the
    # Dev UI, which the runtime does not serve. A write in progress when the JVM checkpoints leaves
    # the file open, and the restored JVM cannot reopen it.
    "-Dquarkus.builder.metrics.enabled=false",
]

QuarkusTestCheckpointInfo = provider(
    doc = "A test checkpoint: a test JVM whose Quarkus test mode has started and is idle.",
    fields = {
        "archive": "The checkpoint, one zstd-compressed tar: `checkpoint/`, the JDK's checkpoint " +
                   "image, and `runtime/`, the JVM's runtime directory, holding its session and the " +
                   "jar it starts from.",
    },
)

_TAR_TOOLCHAIN_TYPE = "@tar.bzl//tar/toolchain:target_type"

def _test_class_directory(ctx):
    """The class directory of the test library compiling `test_classes`, or None.

    The test JVM reads its tests' classes from this one directory, mounted at a fixed path, so
    Quarkus's test discovery finds only this test's classes. It is `test_class_library`'s, or the
    only dep's.
    """
    library = ctx.attr.test_class_library
    if library:
        matching = [dep for dep in ctx.attr.deps if dep.label == library.label]
        if not matching:
            fail("quarkus_test rule '{}': test_class_library {} is not one of deps".format(ctx.label.name, library.label))
        dep = matching[0]
    elif len(ctx.attr.deps) == 1:
        dep = ctx.attr.deps[0]
    else:
        return None
    directories = dep[QuarkusBazelTargetGraphInfo].workspace_outputs if QuarkusBazelTargetGraphInfo in dep else []
    if len(directories) != 1:
        fail("quarkus_test rule '{}': the test class library {} has no single class directory".format(ctx.label.name, dep.label))
    return directories[0]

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

def _canonical_dep_classes(ctx):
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

    Args:
        ctx: Rule context.

    Returns:
        A struct with `files` (the substituted directories, for runfiles),
        `replace` (a target's first output jar path mapped to its directories)
        and `drop` (the remaining output jar paths).
    """
    files = []
    replace = {}
    drop = {}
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

def _test_environment(ctx):
    """The declared environment, and shell lines exporting it with absolute runfiles paths.

    A `$(rootpath <label>)` or `$(location <label>)` of a `data` label in a value is that label's
    runfiles path. Bazel exports it relative to the runfiles tree, where a test starts, but the
    test JVM runs from a project directory of its own, so the launcher exports each such value
    again with every path made absolute. Other expressions are refused.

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
            words.append('"${WORKSPACE_DIR}"/' + shell.quote(path))
            words.append(shell.quote(part[end + 1:]))
        environment[name] = ctx.expand_location(value, ctx.attr.data)
        exports.append("export {}={}".format(name, "".join(words)))
        exports_by_name[name] = exports[-1]
    return environment, exports, exports_by_name

def _test_impl(ctx, integration):
    if not ctx.attr.deps:
        rule_name = "quarkus_integration_test" if integration else "quarkus_test"
        fail("{} rule '{}' requires at least one dependency in 'deps'".format(rule_name, ctx.label.name))

    runtime_classpath = collect_runtime_classpath(ctx.attr.deps + ctx.attr.model_private_deps)
    conditional_classpath = collect_runtime_classpath([single_transitioned_target(ctx.attr.conditional_deps)])
    deploy_classpath = collect_deployment_classpath(single_transitioned_target(ctx.attr.deployment_deps), ctx.attr.deps)
    model_parts = application_model_parts(ctx.attr.deps, runtime_classpath, deploy_classpath, [dep.label for dep in ctx.attr.model_private_deps])
    test_application = getattr(ctx.attr, "test_application", None)
    coverage_enabled = ctx.configuration.coverage_enabled and not integration

    # An in-process Quarkus test runs in Quarkus test mode in its own JVM (test_worker_launcher),
    # which a test checkpoint can restore; coverage and integration tests run the direct launcher.
    test_mode = not integration and not coverage_enabled
    if test_mode:
        application_name = (test_application or ctx.attr.deps[0]).label.name
    else:
        application_name = ctx.label.name
    model = ctx.actions.declare_file(ctx.label.name + ".quarkus-bazel-model-v1.json")

    # Runtime classpath (for both JUnit -cp and quarkifier --application-classpath)
    # and the user-built jars used for test discovery and test-time model path
    # resolution. The serialized ApplicationModel already supplies Quarkus's
    # application roots; these jars must not be added to OUTPUT_SOURCES_DIR or
    # every workspace class is indexed twice.
    # Extension runtime jars are excluded from direct_jars because they are not
    # local application outputs.
    canonical = _canonical_dep_classes(ctx)
    cp_file = write_runfiles_paths_file(ctx, "_cp.txt", _canonical(runtime_classpath.to_list(), canonical), ":")
    declared_build_properties = ctx.attr.build_properties if not integration else {}
    ext_rt_jars = collect_extension_runtime_jars(ctx.attr.deps)
    direct_jars_file = write_runfiles_paths_file(ctx, "_direct_jars.txt", _canonical(collect_local_app_jars(ctx.attr.deps, runtime_classpath, ext_rt_jars), canonical), ",")
    model_artifacts = depset(
        direct = ctx.files.deployment_artifacts + canonical.files,
        transitive = [model_parts.model_artifacts, runtime_classpath, conditional_classpath, deploy_classpath],
    )
    artifact_paths_file = _write_artifact_paths_file(ctx, model_artifacts)

    tool_jar = ctx.file.quarkifier_tool
    java_runtime = ctx.attr._java_runtime[java_common.JavaRuntimeInfo]
    if test_mode and (ctx.attr.test_packages or not ctx.attr.test_classes):
        fail("quarkus_test rule '{}': Quarkus test mode runs the classes test_classes names through its test selection, which takes classes, not packages".format(ctx.label.name))
    if ctx.attr.checkpoint and not test_mode:
        fail("quarkus_test rule '{}': a test checkpoint restores a Quarkus test-mode JVM, which coverage does not run".format(ctx.label.name))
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

    direct_runfiles = [cp_file, direct_jars_file, artifact_paths_file, model, tool_jar, ctx.file._reports_helper] + coverage_files
    if coverage_jars_file:
        direct_runfiles.append(coverage_jars_file)
    if integration:
        direct_runfiles.append(integration_artifact.artifact)
    runfiles = ctx.runfiles(
        files = direct_runfiles,
        transitive_files = depset(transitive = [model_artifacts, java_runtime.files]),
    )
    if coverage_runfiles:
        runfiles = runfiles.merge(coverage_runfiles)
    data_runfiles = ctx.runfiles().merge_all([
        ctx.runfiles(transitive_files = data[DefaultInfo].files).merge(data[DefaultInfo].default_runfiles)
        for data in ctx.attr.data
    ])
    runfiles = runfiles.merge(data_runfiles)

    if test_mode:
        if not ctx.file.test_mode_runtime or not ctx.attr.core_deployment_deps:
            fail("Quarkus test mode requires the test-mode runtime and core deployment closure supplied by quarkus_test")

        # The test JVM runs the dev jar's classpath: the core deployment closure, then the model's
        # parent-first runtime artifacts (TestRuntimeSession). The Quarkifier reads each core
        # deployment jar at its path below the runfiles directory, in class path order.
        core_deployment_classpath = collect_runtime_classpath([ctx.attr.core_deployment_deps])
        core_deployment_class_path_file = ctx.actions.declare_file(ctx.label.name + ".core-deployment-class-path.txt")
        ctx.actions.write(core_deployment_class_path_file, "".join([
            (file.short_path[3:] if file.short_path.startswith("../") else ctx.workspace_name + "/" + file.short_path) + "\n"
            for file in core_deployment_classpath.to_list()
        ]))
        build_properties_file = write_build_properties(ctx, declared_build_properties)
        runtime_jvm_flags = _TEST_RUNTIME_JVM_FLAGS + _build_property_system_properties(declared_build_properties) + ctx.attr.jvm_flags
        test_mode_files = [core_deployment_class_path_file, ctx.file.test_mode_runtime, build_properties_file, ctx.file._test_runtime_resource_policies]
        checkpoint_path = ""
        if ctx.attr.checkpoint:
            checkpoint_archive = ctx.attr.checkpoint[QuarkusTestCheckpointInfo].archive
            test_mode_files.append(checkpoint_archive)
            checkpoint_path = checkpoint_archive.short_path
        test_class_directory = _test_class_directory(ctx)
        test_class_directory_path = ""
        if test_class_directory:
            test_mode_files.append(test_class_directory)
            test_class_directory_path = test_class_directory.short_path
        elif ctx.attr.checkpoint:
            fail("quarkus_test rule '{}': a test restoring a checkpoint names its test_class_library, the dep compiling test_classes".format(ctx.label.name))

        # bsdtar writes the checkpoint archive and reads it back, zstd-compressed.
        tar = ctx.toolchains[_TAR_TOOLCHAIN_TYPE]
        test_mode_files.append(tar.tarinfo.binary)
        runfiles = runfiles.merge(ctx.runfiles(
            files = test_mode_files,
            transitive_files = depset(transitive = [core_deployment_classpath, tar.default.files]),
        ))

        worker_launcher = ctx.actions.declare_file(ctx.label.name + "_worker_test.sh")
        ctx.actions.expand_template(
            template = ctx.file._worker_launcher_template,
            output = worker_launcher,
            is_executable = True,
            substitutions = {
                "%{app_name}": application_name,
                "%{artifact_paths_file}": artifact_paths_file.short_path,
                "%{bsdtar}": tar.tarinfo.binary.short_path,
                "%{build_properties_file}": build_properties_file.short_path,
                "%{checkpoint}": checkpoint_path,
                "%{core_deployment_class_path}": core_deployment_class_path_file.short_path,
                "%{java_home}": java_runtime.java_home_runfiles_path,
                "%{model_file}": model.short_path,
                "%{reports_helper}": ctx.file._reports_helper.short_path,
                "%{runfiles_env}": "\n".join(runfiles_env),
                "%{runtime_jvm_flags}": " ".join([shell.quote(flag) for flag in runtime_jvm_flags]),
                "%{resource_policies}": ctx.file._test_runtime_resource_policies.short_path,
                "%{test_class_directory}": test_class_directory_path,
                "%{test_mode_runtime_jar}": ctx.file.test_mode_runtime.short_path,
                "%{test_selection}": shell.quote(",".join(ctx.attr.test_classes)),
                "%{tool_jar}": tool_jar.short_path,
                "%{workspace}": ctx.workspace_name,
            },
        )
        launcher = worker_launcher

    assemble_model_from_parts(
        ctx,
        ctx.label.name,
        model_parts,
        conditional_classpath,
        "test",
        application_name = application_name,
        test_application = model_root_ids([test_application])[0] if test_application else None,
        output = model,
    )

    providers = [
        DefaultInfo(executable = launcher, runfiles = runfiles),
        OutputGroupInfo(quarkus_model = depset([model])),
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
        "test_mode_runtime": attr.label(
            allow_single_file = [".jar"],
            doc = "The test JVM's entry point, running Quarkus test mode (set by macro).",
        ),
        "checkpoint": attr.label(
            providers = [QuarkusTestCheckpointInfo],
            doc = "The `quarkus_test_checkpoint` this test restores: its JVM resumes with Quarkus " +
                  "test mode started and idle, and runs this test's classes on demand.",
        ),
        "test_class_library": attr.label(
            doc = "The dep compiling `test_classes`, when deps holds several libraries: the test " +
                  "JVM reads its tests' classes from this library's class directory alone, so " +
                  "Quarkus's test discovery finds only them. A test restoring a `checkpoint` names " +
                  "it unless deps is that one library.",
        ),
        "_worker_launcher_template": attr.label(default = Label("//quarkus/private:test_worker_launcher.sh.tpl"), allow_single_file = True),
        "_reports_helper": attr.label(default = Label("//quarkus/private:test_reports.sh"), allow_single_file = True),
        "_test_runtime_resource_policies": attr.label(default = Label("//quarkus/private:test_runtime_resource_policies.yaml"), allow_single_file = True),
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
        "core_deployment_deps": attr.label(
            providers = [JavaInfo],
            doc = "Test-mode runtime infrastructure: bootstrap resolvers plus quarkus-core-deployment (set by macro).",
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
    attrs = _test_attrs(),
    toolchains = [_TAR_TOOLCHAIN_TYPE],
    doc = """\
Internal rule — use quarkus_test() macro from @rules_quarkus//quarkus:defs.bzl instead.

Runs @QuarkusTest-annotated JUnit 5 tests with full Quarkus augmentation.
At test time, the quarkifier serializes an ApplicationModel from the actual
runfiles jar paths, then QuarkusTestExtension uses it to bootstrap the
application in Mode.TEST.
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

def _quarkus_test_checkpoint_impl(ctx):
    test = ctx.attr.test
    checkpoint = ctx.actions.declare_file(ctx.label.name + ".tar.zst")
    environment = dict(test[RunEnvironmentInfo].environment) if RunEnvironmentInfo in test else {}

    # The test's launcher, run as the action, starts Quarkus test mode, checkpoints the idle JVM and
    # writes the checkpoint here instead of running tests (test_worker_launcher.sh.tpl).
    environment["QUARKUS_TEST_CHECKPOINT_FILE"] = checkpoint.path
    ctx.actions.run(
        executable = test[DefaultInfo].files_to_run,
        outputs = [checkpoint],
        env = environment,
        mnemonic = "QuarkusTestCheckpoint",
        progress_message = "Checkpointing the started test application of %{label}",
    )
    return [
        DefaultInfo(files = depset([checkpoint])),
        QuarkusTestCheckpointInfo(archive = checkpoint),
    ]

quarkus_test_checkpoint = rule(
    implementation = _quarkus_test_checkpoint_impl,
    doc = """\
Checkpoints a quarkus_test's JVM with Quarkus test mode started and idle.

The action runs `test`'s launcher, which starts test mode without running a test, pauses continuous
testing and checkpoints the JVM (Warp, -XX:CRaCEngine=warp), then writes the image and the JVM's
runtime directory as one zstd-compressed tar, its output. Each quarkus_test of the suite names this
as its `checkpoint`: it reads the archive from its inputs, restores the JVM and runs its classes on
demand. The action needs root
and the kernel's mounts: its `exec_properties` must give it a Firecracker VM, as its tests'.""",
    attrs = {
        "test": attr.label(
            mandatory = True,
            executable = True,
            cfg = "target",
            doc = "A quarkus_test of the suite, or a test rule running one: its runfiles, which hold " +
                  "the suite's test libraries, are those the suite's tests restore the JVM with.",
        ),
    },
)

build_test_args_for_test = _build_test_args
integration_version_error_for_test = _integration_version_error
quarkus_jacoco_present_for_test = _quarkus_jacoco_present
build_property_jvm_flags_for_test = _build_property_jvm_flags
