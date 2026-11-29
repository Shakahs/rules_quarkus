"""Preserve the Quarkus config roots that singlejar would otherwise drop."""

load("@rules_java//java/common:java_info.bzl", "JavaInfo")

def _merge_config_roots_impl(ctx):
    jars = depset(transitive = [dep[JavaInfo].transitive_runtime_jars for dep in ctx.attr.deps])
    output = ctx.actions.declare_file(ctx.label.name + "/src/main/resources/META-INF/quarkus-config-roots.list")
    args = ctx.actions.args()
    args.add(output)
    args.add_all(jars)
    args.use_param_file("@%s", use_always = True)
    args.set_param_file_format("multiline")
    ctx.actions.run(
        executable = ctx.attr._merger[DefaultInfo].files_to_run,
        arguments = [args],
        inputs = jars,
        outputs = [output],
        mnemonic = "MergeQuarkusConfigRoots",
    )
    return [DefaultInfo(files = depset([output]))]

merge_config_roots = rule(
    implementation = _merge_config_roots_impl,
    attrs = {
        "deps": attr.label_list(providers = [JavaInfo]),
        "_merger": attr.label(default = "//quarkifier:config_roots_merger", cfg = "exec", executable = True),
    },
)
