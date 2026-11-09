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
