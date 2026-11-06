"""Packages the declared Quarkus test runtime and executes it in the guest Docker daemon."""

load("@rules_img//img:image.bzl", "image_manifest")
load("@rules_img//img:load.bzl", "image_load")
load("@rules_img//img/private/common:build.bzl", "TOOLCHAINS")
load("@rules_img//img/private/common:layer_attrs.bzl", "layer_attrs")
load("@rules_img//img/private/common:tar_layer.bzl", "create_tar_layer", "resolve_layer_settings")
load("@rules_pkg//pkg:providers.bzl", "PackageFilesInfo")
load(":quarkus_test_impl.bzl", "QuarkusContainerRuntimeInfo", "QuarkusContinuousTestInfo", _quarkus_test = "quarkus_test")

def _runtime_image_layer_impl(ctx):
    # rules_img 0.3.24's layer_from_tar hardcodes the target label in OCI history.
    # Its existing layer factory supports both tar import and content-only history.
    runtime_files = ctx.attr.runtime[PackageFilesInfo].dest_src_map
    arguments = ctx.actions.args()
    arguments.set_param_file_format("multiline")
    arguments.use_param_file("--add-from-file=%s", use_always = True)
    for destination in sorted(runtime_files):
        file = runtime_files[destination]
        arguments.add(destination + "\0" + ("d" if file.is_directory else "f") + file.path)
    return create_tar_layer(
        ctx,
        resolve_layer_settings(ctx),
        extra_args = [arguments],
        extra_inputs = [depset(runtime_files.values())],
    )

_runtime_image_layer = rule(
    implementation = _runtime_image_layer_impl,
    attrs = {
        "runtime": attr.label(providers = [PackageFilesInfo], mandatory = True),
        "history": attr.string_list(default = []),
    } | layer_attrs.common,
    toolchains = TOOLCHAINS,
)

def _container_test_impl(ctx):
    runtime = ctx.attr.runtime[QuarkusContainerRuntimeInfo]
    launcher = ctx.actions.declare_file(ctx.label.name + "_container_test.sh")
    ctx.actions.expand_template(
        template = ctx.file._launcher_template,
        output = launcher,
        is_executable = True,
        substitutions = {
            "%{workspace}": ctx.workspace_name,
            "%{image_digest}": ctx.file.image_digest.short_path,
            "%{image_loader}": ctx.executable.image_loader.short_path,
            "%{image_tag}": ctx.attr.image_tag,
            "%{reuse_runtime}": "true" if ctx.attr.reuse_runtime else "false",
            "%{test_args}": runtime.test_args,
            "%{runfiles_env}": "\n".join([runtime.environment_exports[name] for name in sorted(runtime.environment_exports)]),
            "%{reports_helper}": ctx.file._reports_helper.short_path,
        },
    )
    runfiles = ctx.runfiles(files = [ctx.file.image_digest, ctx.executable.image_loader, ctx.file._reports_helper])
    runfiles = runfiles.merge(ctx.attr.image_loader[DefaultInfo].default_runfiles)
    return [
        DefaultInfo(executable = launcher, runfiles = runfiles),
        ctx.attr.runtime[QuarkusContinuousTestInfo],
        ctx.attr.runtime[RunEnvironmentInfo],
    ]

_container_test = rule(
    implementation = _container_test_impl,
    test = True,
    provides = [QuarkusContinuousTestInfo],
    attrs = {
        "runtime": attr.label(providers = [QuarkusContainerRuntimeInfo, QuarkusContinuousTestInfo]),
        "image_digest": attr.label(allow_single_file = True),
        "image_loader": attr.label(executable = True, cfg = "target"),
        "image_tag": attr.string(),
        "reuse_runtime": attr.bool(default = True),
        "_launcher_template": attr.label(default = Label(":test_worker_launcher.sh.tpl"), allow_single_file = True),
        "_reports_helper": attr.label(default = Label(":test_reports.sh"), allow_single_file = True),
    },
)

def quarkus_container_test(name, **kwargs):
    """Keeps test selection outside the immutable runtime image, retaining per-target caching."""
    reuse_runtime = kwargs.get("reuse_runtime", True)
    test_attributes = {}
    for key in ["size", "timeout", "flaky", "shard_count", "args", "tags", "visibility", "target_compatible_with", "exec_compatible_with", "exec_properties", "features", "deprecation"]:
        if key in kwargs:
            test_attributes[key] = kwargs[key]
    properties = dict(test_attributes.get("exec_properties", {}))
    properties.setdefault("test.workload-isolation-type", "firecracker")
    properties.setdefault("test.init-dockerd", "true")
    properties.setdefault("test.recycle-runner", "true")
    properties.setdefault("test.allow-remote-snapshots", "true")
    test_attributes["exec_properties"] = properties
    runtime_kwargs = dict(kwargs)
    runtime_kwargs["container_runtime"] = True
    runtime_kwargs["tags"] = ["manual"]
    runtime_kwargs["visibility"] = ["//visibility:private"]
    runtime_kwargs["reuse_runtime"] = False
    _quarkus_test(name = name + "_runtime", **runtime_kwargs)
    _runtime_image_layer(
        name = name + "_runtime_layer",
        runtime = ":" + name + "_runtime",
        compress = "gzip",
        format = "tar",
        testonly = True,
        tags = ["manual"],
    )
    image_manifest(
        name = name + "_runtime_image",
        base = Label(":test_runtime_base"),
        layers = [":" + name + "_runtime_layer"],
        entrypoint = ["/bin/bash", "-c", "mkdir -p /tmp/quarkus/runtime /tmp/quarkus/runtime-outputs; exec /quarkus/start"],
        env = {
            "RUNFILES_DIR": "/quarkus/runfiles",
            "TEST_TMPDIR": "/tmp/quarkus/runtime",
            "TEST_UNDECLARED_OUTPUTS_DIR": "/tmp/quarkus/runtime-outputs",
            "RULES_QUARKUS_WORKER_ENDPOINT": "/tmp/quarkus/worker.sock",
        },
        working_dir = "/tmp",
        user = "0",
        testonly = True,
        tags = ["manual"],
    )
    native.filegroup(
        name = name + "_runtime_image_digest",
        srcs = [":" + name + "_runtime_image"],
        output_group = "digest",
        testonly = True,
        tags = ["manual"],
    )
    image_repository = native.package_name().lower().replace("/", "-").replace("_", "-") or "runtime"
    image_tag = "docker.io/quarkus-test/" + image_repository + ":" + name.lower().replace("_", "-")
    image_load(
        name = name + "_runtime_image_load",
        image = ":" + name + "_runtime_image",
        tag = image_tag,
        daemon = "docker",
        tool_cfg = "target",
        testonly = True,
        tags = ["manual"],
    )
    _container_test(
        name = name,
        runtime = ":" + name + "_runtime",
        image_digest = ":" + name + "_runtime_image_digest",
        image_loader = ":" + name + "_runtime_image_load",
        image_tag = image_tag,
        reuse_runtime = reuse_runtime,
        **test_attributes
    )
