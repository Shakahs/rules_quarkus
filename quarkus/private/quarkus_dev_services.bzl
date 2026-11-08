"""The container services a Quarkus application's tests and dev mode run beside it.

A `quarkus_dev_services` target is the one declaration of them: the container images the services
start, named by the variables the Compose file and the application's configuration read, and the
Compose project the tests start. It writes them into one shell script (dev_services.sh.tpl), which
the test launchers and the dev launcher source:

  * a quarkus_test or quarkus_integration_test naming it as its `dev_services` starts the guest
    Docker runtime (soci_docker_runtime), exports the image variables and starts the Compose
    project, waiting until every service is running, before its JVM starts: a test restoring a
    checkpoint connects to them as soon as it is restored, and Quarkus, augmenting, discovers only
    the services already running;
  * a dev target naming it exports the image variables; its own Compose Dev Services start the
    project.
"""

load("@bazel_skylib//lib:shell.bzl", "shell")

QuarkusDevServicesInfo = provider(
    doc = "The container services of a Quarkus application's tests and dev mode.",
    fields = {
        "script": "The shell script the launchers source, which defines `start_dev_services` and `export_dev_service_images`.",
        "script_runfiles_path": "The script's path below a runfiles tree.",
        "runfiles": "The script's runfiles: the Docker runtime, the Compose file and the image digests.",
    },
)

def _runfile_path(ctx, file):
    if file.short_path.startswith("../"):
        return file.short_path[3:]
    return ctx.workspace_name + "/" + file.short_path

def _shell_words(words):
    return " ".join([shell.quote(word) for word in words])

def _quarkus_dev_services_impl(ctx):
    image_variables = []
    image_digests = []
    image_targets = []
    for target, variable in ctx.attr.images.items():
        files = target.files.to_list()
        if len(files) != 1:
            fail("quarkus_dev_services '{}': image {} must be one digest file, found {}".format(ctx.label.name, target.label, len(files)))
        image_variables.append(variable)
        image_digests.append(files[0])
        image_targets.append(target)
    for variable in ctx.attr.compose_project_images:
        if variable not in image_variables:
            fail("quarkus_dev_services '{}': compose_project_images names {}, which no image sets".format(ctx.label.name, variable))
    if ctx.file.compose_file and not ctx.attr.compose_project:
        fail("quarkus_dev_services '{}': a compose_file needs its compose_project".format(ctx.label.name))

    docker_runtime = ctx.attr._docker_runtime[DefaultInfo]
    script = ctx.actions.declare_file(ctx.label.name + ".sh")
    ctx.actions.expand_template(
        template = ctx.file._template,
        output = script,
        substitutions = {
            "%{compose_file}": _shell_words([_runfile_path(ctx, ctx.file.compose_file)] if ctx.file.compose_file else [""]),
            "%{compose_profiles}": _shell_words(ctx.attr.compose_profiles),
            "%{compose_project}": _shell_words([ctx.attr.compose_project]),
            "%{compose_project_images}": _shell_words(ctx.attr.compose_project_images),
            "%{docker_runtime}": _shell_words([_runfile_path(ctx, docker_runtime.files_to_run.executable)]),
            "%{image_digests}": _shell_words([_runfile_path(ctx, digest) for digest in image_digests]),
            "%{image_repository}": _shell_words([ctx.attr.image_repository]),
            "%{image_variables}": _shell_words(image_variables),
        },
    )
    runfiles = ctx.runfiles(
        files = [script, docker_runtime.files_to_run.executable] + image_digests + ([ctx.file.compose_file] if ctx.file.compose_file else []),
    ).merge_all([docker_runtime.default_runfiles] + [target[DefaultInfo].default_runfiles for target in image_targets])
    return [
        DefaultInfo(files = depset([script]), runfiles = runfiles),
        QuarkusDevServicesInfo(script = script, script_runfiles_path = _runfile_path(ctx, script), runfiles = runfiles),
    ]

quarkus_dev_services = rule(
    implementation = _quarkus_dev_services_impl,
    doc = """\
The container services a Quarkus application's tests and dev mode run beside it: the images they
start and the Compose project the tests start. A quarkus_test, quarkus_integration_test or
quarkus_app's dev target names it as its `dev_services`.""",
    attrs = {
        "images": attr.label_keyed_string_dict(
            allow_files = True,
            doc = "Each container image the services start, a file holding its digest, keyed to the " +
                  "variable that names it to the Compose file and the application's configuration: " +
                  "`<image_repository>@<digest>`. A digest file's runfiles are the image's: a test " +
                  "runs only once they exist, such as the image's publication to the registry.",
        ),
        "image_repository": attr.string(
            mandatory = True,
            doc = "The registry repository every image is pulled from by its digest.",
        ),
        "compose_file": attr.label(
            allow_single_file = True,
            doc = "The Compose project the tests start before their JVM.",
        ),
        "compose_profiles": attr.string_list(
            doc = "The Compose profiles the tests start the project with.",
        ),
        "compose_project": attr.string(
            doc = "The prefix of the Compose project's name, which the digests of " +
                  "`compose_project_images` complete: a project of other images is another " +
                  "project. The launchers export the name as RULES_QUARKUS_COMPOSE_PROJECT, for " +
                  "the application's `quarkus.compose.devservices.project-name`.",
        ),
        "compose_project_images": attr.string_list(
            doc = "The variables of the images the Compose project's services start.",
        ),
        "_docker_runtime": attr.label(
            default = Label("//quarkus/private:soci_docker_runtime"),
            executable = True,
            cfg = "target",
        ),
        "_template": attr.label(
            default = Label("//quarkus/private:dev_services.sh.tpl"),
            allow_single_file = True,
        ),
    },
)
