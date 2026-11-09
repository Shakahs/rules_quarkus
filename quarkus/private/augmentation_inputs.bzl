"""Packages declared augmentation artifacts at their runfiles paths using upstream mksquashfs."""

def _pseudo_quote(path):
    return '"' + path.replace("\\", "\\\\").replace('"', '\\"') + '"'

def _artifact_definitions(artifact, directory_expander):
    file = artifact.file
    destination = artifact.runfiles_path
    if not file.is_directory:
        return [_pseudo_quote(destination) + " h " + _pseudo_quote(file.path)]
    definitions = [_pseudo_quote(destination) + " d 0555 0 0"]
    for child in directory_expander.expand(file):
        relative_path = child.path[len(file.path) + 1:]
        definitions.append(_pseudo_quote(destination + "/" + relative_path) + " h " + _pseudo_quote(child.path))
    return definitions

def _compression_resources(os_name, input_count):
    return {"cpu": 4, "memory": 1536}

def compress_augmentation_inputs(ctx, files, mksquashfs):
    """Creates one LZ4 SquashFS from declared files and expanded tree artifacts."""
    image = ctx.actions.declare_file(ctx.label.name + ".augmentation-inputs.squashfs")
    options = ctx.actions.args()
    options.add("-")
    options.add(image)
    options.add_all([
        "-comp", "lz4", "-b", "1M", "-processors", "4", "-mem", "1G",
        "-noappend", "-no-progress", "-no-xattrs", "-all-root",
        "-mkfs-time", "0", "-all-time", "0", "-pd", "d 0555 0 0", "-pf",
    ])
    definitions = ctx.actions.args()
    definitions.add_all([
        struct(
            file = file,
            runfiles_path = file.short_path[3:] if file.short_path.startswith("../") else ctx.workspace_name + "/" + file.short_path,
        )
        for file in files.to_list()
    ], map_each = _artifact_definitions)
    definitions.use_param_file("%s", use_always = True)
    definitions.set_param_file_format("multiline")
    ctx.actions.run(
        executable = mksquashfs[DefaultInfo].files_to_run,
        inputs = files,
        outputs = [image],
        arguments = [options, definitions],
        mnemonic = "QuarkusAugmentationInputs",
        progress_message = "Compressing augmentation inputs of {} with SquashFS/LZ4".format(ctx.label),
        resource_set = _compression_resources,
    )
    return image
