"""The container services a Quarkus application's tests and dev mode run beside it.

A `quarkus_dev_services` target is the one declaration of them: the container images the services
start, named by the variables the Compose file and the application's configuration read, and the
Compose project the tests start. It writes them into one shell script (dev_services.sh.tpl), which
the test launchers and the dev launcher source:

  * a quarkus_test or quarkus_integration_test naming it as its `dev_services` starts the guest
    Docker runtime, exports the image variables and starts the Compose project, its services
    with `prebaked_service_data` starting from those declared data directories, before the JVM;
  * a dev target naming it loads the images with their `image_loaders` and exports the image
    variables; its own Compose Dev Services start the project.
"""

load("@bazel_skylib//lib:shell.bzl", "shell")

QuarkusDevServicesInfo = provider(
    doc = "The container services of a Quarkus application's tests and dev mode.",
    fields = {
        "script": "The shell script the launchers source, which defines `start_dev_services` and `export_dev_service_images`.",
        "script_runfiles_path": "The script's path below a runfiles tree.",
        "runfiles": "The script's runfiles: the Docker runtime, the Compose file and the image digests.",
        "dev_runfiles": "The runfiles of dev mode: `runfiles` and the image loaders.",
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
    loaders_by_variable = {}
    for target, variable in ctx.attr.image_loaders.items():
        if variable not in image_variables:
            fail("quarkus_dev_services '{}': image_loaders names {}, which no image sets".format(ctx.label.name, variable))
        if variable in loaders_by_variable:
            fail("quarkus_dev_services '{}': image_loaders names {} twice".format(ctx.label.name, variable))
        loaders_by_variable[variable] = target
    if loaders_by_variable and len(loaders_by_variable) != len(image_variables):
        fail("quarkus_dev_services '{}': image_loaders must load every image, missing {}".format(
            ctx.label.name,
            [variable for variable in image_variables if variable not in loaders_by_variable],
        ))
    image_loaders = [loaders_by_variable[variable] for variable in image_variables] if loaders_by_variable else []
    for variable in ctx.attr.compose_project_images:
        if variable not in image_variables:
            fail("quarkus_dev_services '{}': compose_project_images names {}, which no image sets".format(ctx.label.name, variable))
    if ctx.file.compose_file and not ctx.attr.compose_project:
        fail("quarkus_dev_services '{}': a compose_file needs its compose_project".format(ctx.label.name))

    if ctx.attr.prebaked_service_data_paths and not ctx.file.compose_file:
        fail("quarkus_dev_services '{}': prebaked_service_data_paths names services of a compose_file".format(ctx.label.name))

    prebaked_services = []
    prebaked_directories = []
    for target, service in ctx.attr.prebaked_service_data.items():
        files = target.files.to_list()
        if len(files) != 1 or not files[0].is_directory:
            fail("quarkus_dev_services '{}': prebaked data for {} must be one declared directory".format(ctx.label.name, service))
        if service in prebaked_services:
            fail("quarkus_dev_services '{}': duplicate prebaked data for {}".format(ctx.label.name, service))
        if service not in ctx.attr.prebaked_service_data_paths:
            fail("quarkus_dev_services '{}': prebaked service {} needs its container path in prebaked_service_data_paths".format(ctx.label.name, service))
        prebaked_services.append(service)
        prebaked_directories.append(files[0])
    for service in ctx.attr.prebaked_service_data_paths:
        if service not in prebaked_services:
            fail("quarkus_dev_services '{}': service {} in prebaked_service_data_paths needs prebaked_service_data".format(ctx.label.name, service))

    # Each prebaked directory's content digest: a resident launcher reuses a retained copy of the
    # directory only while it was copied from a directory of this digest (dev_services.sh.tpl).
    prebaked_digests = []
    for index, directory in enumerate(prebaked_directories):
        digest = ctx.actions.declare_file("{}.prebaked-service-data-{}.sha256".format(ctx.label.name, index))
        ctx.actions.run_shell(
            inputs = [directory],
            outputs = [digest],
            arguments = [directory.path, digest.path],
            command = 'output="$PWD/$2" && cd "$1" && ' +
                      "find . \\( -type f -o -type l \\) -print0 | LC_ALL=C sort -z | " +
                      "xargs -0 --no-run-if-empty sha256sum | sha256sum | cut -d' ' -f1 >\"$output\"",
            mnemonic = "PrebakedServiceDataDigest",
            progress_message = "Digesting the prebaked data of %{label}",
        )
        prebaked_digests.append(digest)

    # Starts read declared directory inputs directly. Compose's bind mount replaces an
    # image-declared volume at the same target without copying image data. JSON is YAML, which
    # Compose reads.
    prebaked_service_data_compose_file = ctx.actions.declare_file(ctx.label.name + ".prebaked-service-data.json")
    ctx.actions.write(
        output = prebaked_service_data_compose_file,
        content = json.encode({"services": {
            service: {"volumes": [{
                "type": "bind",
                "source": "${RULES_QUARKUS_PREBAKED_SERVICE_DATA_" + str(index) + "}",
                "target": ctx.attr.prebaked_service_data_paths[service],
                "bind": {"create_host_path": False},
            }]}
            for index, service in enumerate(prebaked_services)
        }}),
    )

    container_store_files = ctx.files.container_store
    if container_store_files and (len(container_store_files) != 1 or container_store_files[0].is_directory):
        fail("container_store must provide one prepared SquashFS image")
    container_store_metadata_files = ctx.files.container_store_metadata
    if bool(container_store_files) != bool(container_store_metadata_files):
        fail("container_store and container_store_metadata must be provided together")
    docker_runtime = (ctx.attr._input_docker_runtime if container_store_files else ctx.attr._docker_runtime)[DefaultInfo]
    script = ctx.actions.declare_file(ctx.label.name + ".sh")
    ctx.actions.expand_template(
        template = ctx.file._template,
        output = script,
        substitutions = {
            "%{prebaked_service_data_compose_file}": _shell_words([_runfile_path(ctx, prebaked_service_data_compose_file)]),
            "%{prebaked_service_directories}": _shell_words([_runfile_path(ctx, directory) for directory in prebaked_directories]),
            "%{prebaked_service_digests}": _shell_words([_runfile_path(ctx, digest) for digest in prebaked_digests]),
            "%{prebaked_services}": _shell_words(prebaked_services),
            "%{compose_file}": _shell_words([_runfile_path(ctx, ctx.file.compose_file)] if ctx.file.compose_file else [""]),
            "%{compose_profiles}": _shell_words(ctx.attr.compose_profiles),
            "%{compose_project}": _shell_words([ctx.attr.compose_project]),
            "%{compose_project_images}": _shell_words(ctx.attr.compose_project_images),
            "%{logged_services}": _shell_words(ctx.attr.logged_services),
            "%{docker_runtime}": _shell_words([_runfile_path(ctx, docker_runtime.files_to_run.executable)]),
            "%{container_store}": _shell_words([_runfile_path(ctx, container_store_files[0]) if container_store_files else ""]),
            "%{container_store_metadata}": _shell_words([_runfile_path(ctx, ctx.file.container_store_metadata) if ctx.file.container_store_metadata else ""]),
            "%{image_digests}": _shell_words([_runfile_path(ctx, digest) for digest in image_digests]),
            "%{image_repository}": _shell_words([ctx.attr.image_repository]),
            "%{image_loaders}": _shell_words([_runfile_path(ctx, loader[DefaultInfo].files_to_run.executable) for loader in image_loaders]),
            "%{image_variables}": _shell_words(image_variables),
        },
    )
    runfiles = ctx.runfiles(
        files = [script, prebaked_service_data_compose_file, docker_runtime.files_to_run.executable] + container_store_files + container_store_metadata_files + prebaked_directories + prebaked_digests + image_digests + ([ctx.file.compose_file] if ctx.file.compose_file else []),
    ).merge_all([docker_runtime.default_runfiles] + [target[DefaultInfo].default_runfiles for target in image_targets])
    dev_runfiles = runfiles.merge_all([
        ctx.runfiles(files = [loader[DefaultInfo].files_to_run.executable]).merge(loader[DefaultInfo].default_runfiles)
        for loader in image_loaders
    ])
    return [
        DefaultInfo(files = depset([script]), runfiles = runfiles),
        QuarkusDevServicesInfo(
            script = script,
            script_runfiles_path = _runfile_path(ctx, script),
            runfiles = runfiles,
            dev_runfiles = dev_runfiles,
        ),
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
        "image_loaders": attr.label_keyed_string_dict(
            cfg = "target",
            doc = "Each image's loader into dev mode's container runtime (rules_img's `image_load`), " +
                  "keyed to the image's variable. Given, it loads every image, each tagged " +
                  "`<image_repository>:<digest hex>`: a runtime without containerd's image store " +
                  "rewrites the manifest on load, so the digest no longer names the image. Dev mode " +
                  "runs the loaders and names each image by that tag; tests are unaffected.",
        ),
        "image_repository": attr.string(
            mandatory = True,
            doc = "The repository prefix naming each image by its digest in the container runtime.",
        ),
        "container_store": attr.label(
            doc = "A Bazel-prepared zstd-compressed SquashFS image containing immutable containerd snapshots, mounted read-only from workspace inputs at /var/lib/quarkus-container-images.",
        ),
        "container_store_metadata": attr.label(
            allow_single_file = True,
            doc = "The prepared ext4 containerd metadata filesystem, with committed snapshot fs symlinks into container_store. Mounted from workspace inputs at /var/lib/containerd for metadata and writable container layers.",
        ),
        "compose_file": attr.label(
            allow_single_file = True,
            doc = "The Compose project the tests start alongside their application.",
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
        "logged_services": attr.string_list(
            doc = "Compose services whose logs each test action saves among its undeclared outputs, " +
                  "as dev-services/<service>.log: every line the service's container printed, an " +
                  "exited container's included.",
        ),
        "prebaked_service_data_paths": attr.string_dict(
            doc = "Each Compose service of `prebaked_service_data`, keyed to its data directory " +
                  "in the container, where its prebaked directory is bind-mounted.",
        ),
        "prebaked_service_data": attr.label_keyed_string_dict(
            doc = "Each declared Bazel data directory keyed to its Compose service. Test starts " +
                  "bind-mount these inputs at the container paths in prebaked_service_data_paths. " +
                  "REAPI Firecracker inputs are action-private and writable; no Docker volume is " +
                  "populated from the image.",
        ),
        "_docker_runtime": attr.label(
            default = Label("//quarkus/private:docker_runtime"),
            executable = True,
            cfg = "target",
        ),
        "_input_docker_runtime": attr.label(
            default = Label("//quarkus/private:input_docker_runtime"),
            executable = True,
            cfg = "target",
        ),
        "_template": attr.label(
            default = Label("//quarkus/private:dev_services.sh.tpl"),
            allow_single_file = True,
        ),
    },
)
