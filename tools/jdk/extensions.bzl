"""The JDK every Java action, Scala compile and test runs on: Azul Zulu with CRaC.

OpenJDK's Coordinated Restore at Checkpoint (https://github.com/openjdk/crac) ships in Azul's
Zulu CRaC builds, which carry the `jdk.crac` module and its checkpoint engines (`criu`,
`warp`, `simengine`). The Quarkus test runtime checkpoints its JVM between test actions and
restores it in the next (rules_quarkus docs/test-runtime-reuse.md), so the build runs on this
distribution rather than a JDK without CRaC.

rules_java's `remote_java_repository` downloads the archive and defines the runtime and
bootstrap runtime toolchains for it, selected by `--java_runtime_version=zulu_crac_<version>`
(.bazelrc). It is a macro, which MODULE.bazel cannot call, so this extension calls it.

Azul's metadata API lists newer builds, with their sha256:
https://api.azul.com/metadata/v1/zulu/packages/?java_version=27&os=linux&arch=x64&crac_supported=true&archive_type=tar.gz&java_package_type=jdk&latest=true
"""

load("@rules_java//toolchains:remote_java_repository.bzl", "remote_java_repository")

ZULU_CRAC_JDK_RELEASE = "zulu27.28.101-ca-crac-jdk27.0.0-linux_x64"

def _zulu_crac_jdk_impl(module_ctx):
    remote_java_repository(
        name = "zulu_crac_jdk",
        prefix = "zulu_crac",
        version = "27",
        target_compatible_with = [
            "@platforms//os:linux",
            "@platforms//cpu:x86_64",
        ],
        sha256 = "65f9dee7d4a700fa013c336e4a969f94ffc8e5970485ef3ee0ee43149a03569d",
        strip_prefix = ZULU_CRAC_JDK_RELEASE,
        urls = ["https://cdn.azul.com/zulu/bin/" + ZULU_CRAC_JDK_RELEASE + ".tar.gz"],
    )
    return module_ctx.extension_metadata(reproducible = True)

zulu_crac_jdk = module_extension(implementation = _zulu_crac_jdk_impl)
