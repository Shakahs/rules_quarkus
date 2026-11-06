"""Exercises remote worker file transport without executing application tests."""

def _worker_transport_output_impl(ctx):
    output = ctx.actions.declare_file(ctx.label.name + ".txt")
    arguments = ctx.actions.args()
    arguments.add(output.path)
    arguments.add(ctx.label.name)
    arguments.use_param_file("@%s", use_always = True)
    arguments.set_param_file_format("multiline")
    ctx.actions.run(
        executable = ctx.executable._worker,
        tools = [ctx.attr._worker[DefaultInfo].files_to_run],
        inputs = ctx.files.previous,
        outputs = [output],
        arguments = [arguments],
        mnemonic = "QuarkusWorkerTransport",
        # This diagnostic must reach the executor; a cached UUID cannot prove
        # that the hosted service delivered a live worker's output file.
        execution_requirements = {
            "supports-workers": "1",
            "no-cache": "1",
        },
    )
    return [DefaultInfo(files = depset([output]))]

worker_transport_output = rule(
    implementation = _worker_transport_output_impl,
    attrs = {
        "previous": attr.label(allow_single_file = True),
        "_worker": attr.label(
            default = Label(":transport_probe"),
            executable = True,
            cfg = "exec",
        ),
    },
)
