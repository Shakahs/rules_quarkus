"""Implementation of the quarkus_dev rule.

Launches a Quarkus application in dev mode with the Quarkus Dev UI.
The process blocks until terminated (Ctrl+C / SIGTERM).

When source or code-generation input directories are detected in deps, the
rule also wires a file watcher (BazelFileWatcher) that rebuilds the dev target
on a source change. Quarkus runs each workspace module from the directory Bazel
built for it, named in the application model, so the rebuild itself is what
Quarkus finds changed: nothing is copied out of Bazel's output tree.
"""

load("@bazel_lib//lib:lists.bzl", "unique")
load("@bazel_skylib//lib:shell.bzl", "shell")
load("@rules_java//java/common:java_common.bzl", "java_common")
load("@rules_java//java/common:java_info.bzl", "JavaInfo")
load("//quarkus/private:application_model_aspect.bzl", "collect_all_model_artifacts", "model_root_ids", "quarkus_application_model_aspect")
load("//quarkus/private:build_properties.bzl", "write_build_properties")
load("//quarkus/private:continuous_tests.bzl", "merge_continuous_tests")
load("//quarkus/private:classpath_utils.bzl", "collect_deployment_classpath", "collect_local_app_jars", "collect_resource_dir_paths", "collect_runtime_classpath", "collect_source_dir_paths", "collect_test_watch_dir_paths", "collect_watch_dir_paths", "quarkus_extension_deployment_classpath_aspect", "write_runfiles_paths_file")
load("//quarkus/private:coverage_transition.bzl", "disable_coverage_transition", "single_transitioned_target")
load("//quarkus/private:model_assembly.bzl", "assemble_application_model", "assemble_model_from_parts")
load("//quarkus/private:quarkus_codegen_impl.bzl", "collect_codegen_input_dirs", "quarkus_codegen_metadata_aspect")
load("//quarkus/private:quarkus_dev_services.bzl", "QuarkusDevServicesInfo")
load("//quarkus/private:quarkus_test_impl.bzl", "QuarkusContinuousTestInfo")

def _hot_reload_bazel_target(ctx):
    """Returns the label the file watcher rebuilds on a source change.

    This must be the dev target itself, never its deps: building the dev target
    rebuilds exactly what the session runs, its deps in the dev target's
    configuration together with its dev_deps and project files.

    Args:
        ctx: Rule context for the dev target.
    Returns:
        A single-element list holding the target label (e.g. ["//pkg:app_dev"]).
    """

    # str(label) is "@@//pkg:name" (or "@//pkg:name" pre-Bazel 7); strip
    # the canonical repo prefix for CLI invocation.
    return [str(ctx.label).lstrip("@")]

def _write_csv_file(ctx, name_suffix, values):
    out = ctx.actions.declare_file(ctx.label.name + name_suffix)
    ctx.actions.write(output = out, content = ",".join(values))
    return out

def _collect_project_files(ctx):
    """Pairs each dev_project_files output with the workspace directory it is mirrored into.

    Args:
        ctx: Rule context for the dev target.
    Returns:
        A struct of `lines` ("<exec path>\\t<directory>", one per output) and `files`,
        the depset of those outputs.
    """
    lines = []
    outputs = []
    for target, directory in ctx.attr.dev_project_files.items():
        if not directory or directory.startswith("/") or ".." in directory.split("/") or "\t" in directory or "\n" in directory:
            fail("dev_project_files: '{}' must be a workspace-relative directory; got '{}'".format(target.label, directory))
        for output in target[DefaultInfo].files.to_list():
            lines.append("{}\t{}".format(output.path, directory))
            outputs.append(output)
    return struct(lines = lines, files = depset(outputs))

def _continuous_tests(ctx, conditional_classpath):
    """The TEST model of the tests the dev target runs continuously, and what the dev JVM takes on.

    Args:
        ctx: Rule context for the dev target.
        conditional_classpath: Depset of conditional dependency candidates.
    Returns:
        A struct of the `model`, the `jvm_flags_file`, the shell `environment_exports`, the tests'
        `runtime_classpath`, and the `files` and `runfiles` the tests run from; or None when the
        dev target runs no tests.
    """
    if not ctx.attr.continuous_tests:
        return None
    tests = merge_continuous_tests(ctx, ctx.attr.continuous_tests, ctx.attr.build_properties)
    model = assemble_model_from_parts(
        ctx,
        ctx.label.name + "_continuous_tests",
        tests.model_parts,
        conditional_classpath,
        "test",
        # The dev model's application, which quarkus_app takes from its first dep.
        test_application = model_root_ids(ctx.attr.deps)[0],
    )
    jvm_flags_file = ctx.actions.declare_file(ctx.label.name + "_continuous_test_jvm_flags.txt")
    ctx.actions.write(output = jvm_flags_file, content = "".join([flag + "\n" for flag in tests.jvm_flags]))
    parts = tests.model_parts
    return struct(
        model = model,
        jvm_flags_file = jvm_flags_file,
        environment_exports = tests.environment_exports,
        runtime_classpath = parts.runtime_classpath,
        files = depset([model, jvm_flags_file], transitive = [parts.model_artifacts, parts.runtime_classpath, parts.deployment_classpath]),
        runfiles = tests.runfiles,
    )

def _write_project_files_file(ctx, lines):
    out = ctx.actions.declare_file(ctx.label.name + "_project_files.txt")
    ctx.actions.write(output = out, content = "".join([line + "\n" for line in lines]))
    return out

def _quarkus_dev_impl(ctx):
    if not ctx.attr.deps:
        fail("quarkus_dev rule '{}' requires at least one dependency in 'deps'".format(ctx.label.name))

    runtime_classpath = collect_runtime_classpath(ctx.attr.deps)
    conditional_classpath = collect_runtime_classpath([single_transitioned_target(ctx.attr.conditional_deps)])
    deployment_classpath = collect_deployment_classpath(single_transitioned_target(ctx.attr.deployment_deps), ctx.attr.deps)
    core_deployment_dep = single_transitioned_target(ctx.attr.core_deployment_deps)
    core_deployment_classpath = collect_runtime_classpath([core_deployment_dep]) if core_deployment_dep else depset()
    model = assemble_application_model(
        ctx,
        ctx.attr.deps,
        runtime_classpath,
        conditional_classpath,
        deployment_classpath,
        "dev",
        ctx.label.name.removesuffix("_dev"),
    )
    continuous_tests = _continuous_tests(ctx, conditional_classpath)

    # The tests' sources are watched as the application's are: a change rebuilds the dev target,
    # whose runfiles hold the tests' classes.
    watch_dirs = collect_watch_dir_paths(ctx.attr.deps, runtime_classpath, ctx.attr.dev_watch_dirs)
    if continuous_tests:
        watch_dirs = unique(watch_dirs + collect_test_watch_dir_paths(continuous_tests.runtime_classpath))
    codegen_input_dirs = collect_codegen_input_dirs(ctx.attr.deps).to_list()
    bazel_targets = _hot_reload_bazel_target(ctx)
    project_files = _collect_project_files(ctx)

    # Classpath and hot-reload metadata files, read by the launcher at runtime
    # and resolved against the runfiles tree.
    files = struct(
        app_cp = write_runfiles_paths_file(ctx, "_app_cp.txt", runtime_classpath, ":"),
        build_properties = write_build_properties(ctx, ctx.attr.build_properties),
        local_app_jars = write_runfiles_paths_file(ctx, "_local_app_jars.txt", depset(collect_local_app_jars(ctx.attr.deps, runtime_classpath)), ":"),
        core_deploy_cp = write_runfiles_paths_file(ctx, "_core_deploy_cp.txt", core_deployment_classpath, ":"),
        source_dirs = _write_csv_file(ctx, "_source_dirs.txt", collect_source_dir_paths(ctx.attr.deps, runtime_classpath)),
        watch_dirs = _write_csv_file(ctx, "_watch_dirs.txt", watch_dirs),
        resource_dirs = _write_csv_file(ctx, "_resource_dirs.txt", collect_resource_dir_paths(ctx.attr.deps, runtime_classpath)),
        bazel_targets = _write_csv_file(ctx, "_bazel_targets.txt", bazel_targets),
        codegen_input_dirs = _write_csv_file(ctx, "_codegen_input_dirs.txt", codegen_input_dirs),
        project_files = _write_project_files_file(ctx, project_files.lines),
    )

    tool_jar = ctx.file.quarkifier_tool
    java_runtime = ctx.attr._java_runtime[java_common.JavaRuntimeInfo]
    launcher = _write_dev_launcher(ctx, tool_jar, files, model, java_runtime, continuous_tests)

    runfiles = ctx.runfiles(
        files = [
            tool_jar,
            files.app_cp,
            files.build_properties,
            files.local_app_jars,
            files.core_deploy_cp,
            files.source_dirs,
            files.watch_dirs,
            files.resource_dirs,
            files.bazel_targets,
            files.codegen_input_dirs,
            files.project_files,
            model,
        ] + ctx.files.deployment_artifacts,
        # The project files ride in the runfiles so that building the dev target — which is
        # what the hot-reload watcher does — rebuilds them too.
        transitive_files = depset(transitive = [collect_all_model_artifacts(ctx.attr.deps), runtime_classpath, conditional_classpath, deployment_classpath, core_deployment_classpath, java_runtime.files, project_files.files] + ([continuous_tests.files] if continuous_tests else [])),
    )
    if continuous_tests:
        runfiles = runfiles.merge(continuous_tests.runfiles)
    if ctx.attr.dev_services:
        runfiles = runfiles.merge(ctx.attr.dev_services[QuarkusDevServicesInfo].dev_runfiles)

    return [
        DefaultInfo(executable = launcher, runfiles = runfiles),
        OutputGroupInfo(
            quarkus_model = depset([model]),
            quarkus_continuous_test_model = depset([continuous_tests.model] if continuous_tests else []),
        ),
    ]

def _join_dev_build_args(args):
    """Validates and comma-joins dev_build_args; fails if any entry contains a comma."""
    for arg in args:
        if "," in arg:
            fail("dev_build_args: commas are not supported (used as delimiter); got '{}'".format(arg))
    return ",".join(args)

def _write_dev_launcher(ctx, tool_jar, files, model_file, java_runtime, continuous_tests):
    """Expands the dev launcher template with the metadata file locations."""
    launcher = ctx.actions.declare_file(ctx.label.name + "_dev.sh")
    ctx.actions.expand_template(
        template = ctx.file._dev_launcher_template,
        output = launcher,
        substitutions = {
            "%{app_cp_file}": files.app_cp.short_path,
            "%{app_name}": ctx.label.name.removesuffix("_dev"),
            "%{bazel_targets_file}": files.bazel_targets.short_path,
            "%{build_properties_file}": files.build_properties.short_path,
            "%{dev_build_args}": _join_dev_build_args(ctx.attr.dev_build_args),
            "%{codegen_input_dirs_file}": files.codegen_input_dirs.short_path,
            "%{dev_services_script}": ctx.attr.dev_services[QuarkusDevServicesInfo].script_runfiles_path if ctx.attr.dev_services else "",
            "%{continuous_test_environment}": "\n".join(continuous_tests.environment_exports) if continuous_tests else "",
            "%{continuous_test_jvm_flags_file}": continuous_tests.jvm_flags_file.short_path if continuous_tests else "",
            "%{continuous_test_model}": continuous_tests.model.short_path if continuous_tests else "",
            "%{core_deploy_cp_file}": files.core_deploy_cp.short_path,
            "%{java_home}": java_runtime.java_home_runfiles_path,
            "%{local_app_jars_file}": files.local_app_jars.short_path,
            "%{main_class}": shell.quote(ctx.attr.main_class),
            "%{model_file}": model_file.short_path,
            "%{project_files_file}": files.project_files.short_path,
            "%{resource_dirs_file}": files.resource_dirs.short_path,
            "%{source_dirs_file}": files.source_dirs.short_path,
            "%{watch_dirs_file}": files.watch_dirs.short_path,
            "%{tool_jar}": tool_jar.short_path,
            "%{workspace}": ctx.workspace_name,
        },
        is_executable = True,
    )
    return launcher

quarkus_dev_rule = rule(
    implementation = _quarkus_dev_impl,
    executable = True,
    attrs = {
        "build_properties": attr.string_dict(
            doc = "Declared build-time properties passed hermetically to Quarkus dev mode.",
        ),
        "conditional_catalog": attr.label(allow_single_file = [".json"], mandatory = True),
        "conditional_deps": attr.label(
            mandatory = True,
            cfg = disable_coverage_transition,
            providers = [JavaInfo],
        ),
        "core_deployment_deps": attr.label(
            cfg = disable_coverage_transition,
            doc = "Dev process infrastructure — bootstrap resolvers plus quarkus-core-deployment (set by macro).",
        ),
        "deployment_deps": attr.label(
            cfg = disable_coverage_transition,
            doc = "Resolved Quarkus deployment closure (set by macro).",
        ),
        "deployment_catalog": attr.label(
            allow_single_file = [".json"],
            mandatory = True,
            doc = "Internal deployment resolver graph catalog (set by macro).",
        ),
        "deployment_artifacts": attr.label(mandatory = True),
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
            cfg = disable_coverage_transition,
            aspects = [
                quarkus_extension_deployment_classpath_aspect,
                quarkus_application_model_aspect,
                quarkus_codegen_metadata_aspect,
            ],
            providers = [JavaInfo],
            doc = "java_library and Maven artifact targets.",
        ),
        "continuous_tests": attr.label_list(
            cfg = disable_coverage_transition,
            providers = [QuarkusContinuousTestInfo],
            doc = """\
quarkus_test targets of the application that dev mode runs continuously, in its own JVM, as
Quarkus's continuous testing does: their tests are assembled into one TEST model whose
application is this target's, and a hot-reload rebuild of this target rebuilds them too. Their
environment, data, JVM flags and test-augmentation properties become the dev process's.
""",
        ),
        "dev_services": attr.label(
            providers = [QuarkusDevServicesInfo],
            doc = "The `quarkus_dev_services` dev mode runs beside: the launcher exports the " +
                  "images' variables, which the application's Dev Services start.",
        ),
        "dev_watch_dirs": attr.string_list(
            doc = """\
Workspace-relative directories the hot-reload watcher observes beyond the source
roots derived from `deps` (e.g. ["web/js/src/main/scala"]). Sources that reach the
application as a built asset rather than as a classpath entry — a linked Scala.js
module, say — have no dependency edge to derive a source root from, so the
application names them here. A change below one of them rebuilds the dev target
exactly as a change to a derived source root does.
""",
        ),
        "dev_project_files": attr.label_keyed_string_dict(
            allow_files = True,
            cfg = disable_coverage_transition,
            doc = """\
Built files the application reads from its project directory rather than its
classpath, keyed by target and valued by the workspace-relative directory each
target's outputs are mirrored into (e.g. {"//web/js:main_dev": "web/jvm/web/scalajs"}).

Each directory belongs to the dev session: after every mirror it holds exactly
the files of its outputs — a directory output contributes its entries at their
relative paths, a file output contributes itself under its own name — and
anything else in it is deleted, so name a directory of its own rather than one
holding checked-in files. The quarkifier mirrors at startup and after every
hot-reload rebuild. A changed file is rewritten in place and an unchanged one is
left alone, so the application's own watcher sees an edit as a modification of
the files it touched.

Some extensions reload a project-directory file in place but restart the
application for the same file on the classpath: the Web Bundler, for one,
watches its local web directory and re-bundles a modified asset without a
restart, while a classpath asset under its web root restarts the application.
The outputs are built in the dev configuration and rebuilt with the dev target.
""",
        ),
        "dev_build_args": attr.string_list(
            doc = """\
Extra flags for the hot-reload `bazel build` (e.g. ["--config=dev"]). Must
match the configuration used to `bazel run` the dev target — otherwise
rebuilt classes land in a different bazel-out tree and hot-reload syncs
stale files. Flags containing commas are not supported.
""",
        ),
        "main_class": attr.string(
            doc = "Override main class, shared from the quarkus_app target.",
        ),
        "quarkifier_tool": attr.label(
            allow_single_file = [".jar"],
            doc = "Quarkifier deploy jar.",
        ),
        "runtime_catalog": attr.label(
            allow_single_file = [".json"],
            mandatory = True,
            doc = "Internal runtime resolver graph catalog (set by macro).",
        ),
        "quarkus_version": attr.string(doc = "Quarkus version (set by macro)."),
        "version": attr.string(
            doc = "Application version shown in Quarkus startup banner.",
        ),
        "_dev_launcher_template": attr.label(
            default = Label("//quarkus/private:dev_launcher.sh.tpl"),
            allow_single_file = True,
        ),
        "_java_runtime": attr.label(
            default = "@bazel_tools//tools/jdk:current_java_runtime",
        ),
        "_allowlist_function_transition": attr.label(
            default = "@bazel_tools//tools/allowlists/function_transition_allowlist",
        ),
    },
)
