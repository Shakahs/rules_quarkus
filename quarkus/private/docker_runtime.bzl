"""Starts the guest Docker daemon with containerd's standard overlayfs snapshotter."""

def _runfile_path(ctx, file):
    if file.short_path.startswith("../"):
        return file.short_path[3:]
    return ctx.workspace_name + "/" + file.short_path

def _docker_runtime_impl(ctx):
    launcher = ctx.actions.declare_file(ctx.label.name + ".sh")
    files = [ctx.file.containerd_config, ctx.file.docker_config]
    ctx.actions.expand_template(
        template = ctx.file._template,
        output = launcher,
        is_executable = True,
        substitutions = {
            "%{containerd_config}": _runfile_path(ctx, ctx.file.containerd_config),
            "%{docker_config}": _runfile_path(ctx, ctx.file.docker_config),
        },
    )
    return [DefaultInfo(executable = launcher, runfiles = ctx.runfiles(files = files))]

docker_runtime = rule(
    implementation = _docker_runtime_impl,
    executable = True,
    attrs = {
        "containerd_config": attr.label(default = Label(":containerd-overlayfs.toml"), allow_single_file = True),
        "docker_config": attr.label(default = Label(":docker-overlayfs.json"), allow_single_file = True),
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
