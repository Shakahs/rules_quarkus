"""Starts the guest Docker daemon with the upstream SOCI snapshotter."""

def _runfile_path(ctx, file):
    if file.short_path.startswith("../"):
        return file.short_path[3:]
    return ctx.workspace_name + "/" + file.short_path

def _soci_docker_runtime_impl(ctx):
    launcher = ctx.actions.declare_file(ctx.label.name + ".sh")
    files = [ctx.file.snapshotter, ctx.file.containerd_config, ctx.file.docker_config, ctx.file.soci_config]
    ctx.actions.expand_template(
        template = ctx.file._template,
        output = launcher,
        is_executable = True,
        substitutions = {
            "%{snapshotter}": _runfile_path(ctx, ctx.file.snapshotter),
            "%{containerd_config}": _runfile_path(ctx, ctx.file.containerd_config),
            "%{docker_config}": _runfile_path(ctx, ctx.file.docker_config),
            "%{soci_config}": _runfile_path(ctx, ctx.file.soci_config),
        },
    )
    return [DefaultInfo(executable = launcher, runfiles = ctx.runfiles(files = files))]

soci_docker_runtime = rule(
    implementation = _soci_docker_runtime_impl,
    executable = True,
    attrs = {
        "snapshotter": attr.label(default = Label("@com_github_awslabs_soci_snapshotter//cmd/soci-snapshotter-grpc"), allow_single_file = True),
        "containerd_config": attr.label(default = Label(":containerd-soci.toml"), allow_single_file = True),
        "docker_config": attr.label(default = Label(":docker-soci.json"), allow_single_file = True),
        "soci_config": attr.label(default = Label(":soci-snapshotter.toml"), allow_single_file = True),
        "_template": attr.label(default = Label(":docker_runtime.sh.tpl"), allow_single_file = True),
    },
)

def _registry_image_load_impl(ctx):
    launcher = ctx.actions.declare_file(ctx.label.name + ".sh")
    ctx.actions.expand_template(
        template = ctx.file._template,
        output = launcher,
        is_executable = True,
        substitutions = {
            "%{index_digest}": _runfile_path(ctx, ctx.file.index_digest),
            "%{manifest_digest}": _runfile_path(ctx, ctx.file.manifest_digest),
            "%{registry_repository}": ctx.attr.registry_repository,
            "%{tag}": ctx.attr.tag,
            "%{digest_tag_prefix}": ctx.attr.digest_tag_prefix,
        },
    )
    return [DefaultInfo(
        executable = launcher,
        runfiles = ctx.runfiles(files = [ctx.file.index_digest, ctx.file.manifest_digest], transitive_files = ctx.attr.publication[DefaultInfo].files),
    )]

registry_image_load = rule(
    implementation = _registry_image_load_impl,
    executable = True,
    attrs = {
        "index_digest": attr.label(allow_single_file = True, mandatory = True),
        "manifest_digest": attr.label(allow_single_file = True, mandatory = True),
        "publication": attr.label(mandatory = True),
        "registry_repository": attr.string(mandatory = True),
        "tag": attr.string(),
        "digest_tag_prefix": attr.string(),
        "_template": attr.label(default = Label(":registry_image_load.sh.tpl"), allow_single_file = True),
    },
)
