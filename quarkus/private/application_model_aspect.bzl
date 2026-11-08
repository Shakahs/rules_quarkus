"Internal aspect that serializes Bazel Java target facts for model assembly."

load("@bazel_lib//lib:lists.bzl", "unique")
load("@rules_java//java/common:java_info.bzl", "JavaInfo")
load("//quarkus:providers.bzl", "QuarkusExtensionInfo")

QuarkusBazelTargetGraphInfo = provider(
    doc = "Internal dependency-graph fragments produced by the Quarkus model aspect.",
    fields = {
        "artifacts": "Depset of runtime artifact Files described by this target graph.",
        "coordinate_keys": "Depset of groupId:artifactId keys in this target graph.",
        "maven_artifacts": "Depset of (Maven repository path, runtime JAR File) pairs.",
        "deployment_artifacts": "Depset of artifact Files in local deployment graphs.",
        "deployment_fragments": "Depset of fragments in local deployment graphs.",
        "fragments": "Depset of runtime JSON fragments for this target graph.",
        "local_deployments": "Local deployment root coordinate/id records.",
        "local_runtime_aliases": "Raw runtime target to packaged extension target aliases.",
        "root_edges": "Direct edge records of this graph root.",
        "root_ids": "Depset of graph node ids represented by this target.",
        "transitive_artifacts": "Runtime artifacts below the root, excluding its outputs.",
        "transitive_fragments": "Runtime fragments below the root, excluding its fragment.",
        "workspace_outputs": "This target's own canonical class directories, the paths the model describes it by.",
    },
)

def _as_list(value):
    if value == None:
        return []
    return value if type(value) == "list" else [value]

def _graphs_for_attr(ctx, attr_name):
    if not hasattr(ctx.rule.attr, attr_name):
        return []
    return [
        dep[QuarkusBazelTargetGraphInfo]
        for dep in _as_list(getattr(ctx.rule.attr, attr_name))
        if QuarkusBazelTargetGraphInfo in dep
    ]

def _file_record(file):
    return {
        "isSource": file.is_source,
        "owner": str(file.owner) if file.owner else None,
        "path": file.path,
        "shortPath": file.short_path,
    }

def _file_path(file):
    return file.path

def _files_attr(ctx, attr_name):
    if not hasattr(ctx.rule.files, attr_name):
        return []
    return [_file_record(file) for file in getattr(ctx.rule.files, attr_name)]

def _raw_files_attr(ctx, attr_name):
    if not hasattr(ctx.rule.files, attr_name):
        return []
    return list(getattr(ctx.rule.files, attr_name))

def _workspace_inputs(ctx):
    return _raw_files_attr(ctx, "srcs") + _raw_files_attr(ctx, "resources")

def _edge_records(graphs, relation, scope):
    edges = []
    for graph in graphs:
        for target_id in graph.root_ids.to_list():
            edges.append({
                "exclusions": [],
                "optional": False,
                "relation": relation,
                "scope": scope,
                "targetId": target_id,
            })
    return edges

def _edge_sort_key(edge):
    return (edge["targetId"], edge["relation"])

def _coordinates(group_id, artifact_id, version):
    return {
        "artifactId": artifact_id,
        "classifier": "",
        "groupId": group_id,
        "type": "jar",
        "version": version,
    }

def _coordinate_key(group_id, artifact_id):
    return group_id + ":" + artifact_id

def _maven_coordinates(ctx):
    coordinates = []
    if hasattr(ctx.rule.attr, "maven_coordinates"):
        coordinates.append(ctx.rule.attr.maven_coordinates)
    if hasattr(ctx.rule.attr, "tags"):
        coordinates.extend([
            tag.removeprefix("maven_coordinates=")
            for tag in ctx.rule.attr.tags
            if tag.startswith("maven_coordinates=")
        ])
    return unique(coordinates)

def _maven_coordinate_keys(ctx):
    keys = []
    for coordinate in _maven_coordinates(ctx):
        parts = coordinate.split(":")
        if len(parts) >= 2:
            keys.append(_coordinate_key(parts[0], parts[1]))
    return keys

def maven_repository_path(coordinate):
    """The repository path of a rules_jvm_external Maven coordinate, including its version/classifier."""
    parts = coordinate.split(":")
    if len(parts) not in [3, 4, 5]:
        fail("Invalid Maven coordinate: " + coordinate)
    group, artifact = parts[:2]
    version = parts[-1]
    extension = parts[2] if len(parts) > 3 else "jar"
    classifier = parts[3] if len(parts) == 5 else ""
    return "{}/{}/{}/{}-{}{}.{}".format(group.replace(".", "/"), artifact, version, artifact, version, "-" + classifier if classifier else "", extension)

def _canonical_workspace_output(ctx, target, output_jars, suffix = ""):
    if target.label.workspace_name:
        return []
    jars = sorted(output_jars, key = _file_path)
    if not jars:
        return []
    output = ctx.actions.declare_directory(ctx.label.name + suffix + ".quarkus-classes")
    args = ctx.actions.args()
    args.add(output.path)
    args.add_all(jars)
    ctx.actions.run(
        executable = ctx.executable._workspace_classes_merger,
        arguments = [args],
        inputs = jars,
        outputs = [output],
        mnemonic = "QuarkusWorkspaceClasses",
        progress_message = "Normalizing workspace classes for {}".format(target.label),
    )
    return [output]

def _target_fragment(ctx, target, edges, coordinates = None, output_jars = None, output_directories = None, suffix = ""):
    target_id = str(target.label) if not suffix else "local-deployment:" + str(target.label)
    output = ctx.actions.declare_file(ctx.label.name + suffix + ".quarkus-target-v1.json")
    build_file = ctx.build_file_path if hasattr(ctx, "build_file_path") else (ctx.label.package + "/BUILD.bazel" if ctx.label.package else "BUILD.bazel")
    java_info = target[JavaInfo]
    content = json.encode({
        "bazelLabel": str(target.label),
        "buildFile": build_file,
        "coordinates": coordinates,
        "edges": sorted(edges, key = _edge_sort_key),
        "neverlink": getattr(ctx.rule.attr, "neverlink", False),
        "outputDirectories": [_file_record(file) for file in (output_directories or [])],
        "package": target.label.package,
        "resources": _files_attr(ctx, "resources"),
        "ruleKind": ctx.rule.kind,
        "runtimeOutputJars": [_file_record(file) for file in (output_jars if output_jars != None else java_info.runtime_output_jars)],
        "schemaVersion": "quarkus-bazel-target-v1",
        "sourceJars": [_file_record(file) for file in java_info.source_jars],
        "sources": _files_attr(ctx, "srcs"),
        "targetId": target_id,
        "targetName": target.label.name,
        "testOnly": getattr(ctx.rule.attr, "testonly", False),
        "workspaceName": target.label.workspace_name,
    }) + "\n"
    ctx.actions.write(output = output, content = content)
    return output

def _standard_child_graphs(ctx):
    edges = []
    graphs = []
    for attr_name, scope in (("deps", "compile"), ("exports", "compile"), ("runtime_deps", "runtime")):
        attr_graphs = _graphs_for_attr(ctx, attr_name)
        graphs.extend(attr_graphs)
        edges.extend(_edge_records(attr_graphs, attr_name, scope))
    return graphs, edges

def _extension_target_facts(ctx, target):
    """Computes model graph facts for a local Quarkus extension target.

    Returns a struct with: direct_fragments, direct_artifacts, root_edges,
    root_ids, extra_transitive_fragments, extra_transitive_artifacts,
    extra_transitive_coordinate_keys, extra_deployment_fragments,
    extra_deployment_artifacts,
    local_deployments, local_runtime_aliases.
    """
    runtime_graphs = _graphs_for_attr(ctx, "runtime")
    deploy_graphs = _graphs_for_attr(ctx, "deployment")
    if len(runtime_graphs) != 1 or len(deploy_graphs) != 1:
        fail("local Quarkus extension '{}' requires one runtime and one deployment graph".format(target.label))
    runtime_graph = runtime_graphs[0]
    deploy_graph = deploy_graphs[0]
    extension = target[QuarkusExtensionInfo]
    root_edges = runtime_graph.root_edges
    runtime_outputs = target[JavaInfo].runtime_output_jars
    workspace_outputs = _canonical_workspace_output(ctx, target, runtime_outputs)
    direct_fragments = [_target_fragment(
        ctx,
        target,
        root_edges,
        coordinates = _coordinates(extension.group_id, extension.artifact_id, extension.version),
        output_directories = workspace_outputs,
    )]
    direct_artifacts = list(runtime_outputs) + list(workspace_outputs) + _workspace_inputs(ctx)

    packaged_deployment_id = "local-deployment:" + str(target.label)
    dep_fragment = _target_fragment(
        ctx,
        target,
        deploy_graph.root_edges,
        coordinates = _coordinates(extension.group_id, extension.artifact_id + "-deployment", extension.version),
        output_jars = [extension.deployment_jar],
        suffix = ".deployment",
    )
    extra_deployment_fragments = depset(
        direct = [dep_fragment],
        transitive = [deploy_graph.fragments, deploy_graph.deployment_fragments],
    )
    extra_deployment_artifacts = depset(
        direct = [extension.deployment_jar],
        transitive = [deploy_graph.transitive_artifacts, deploy_graph.deployment_artifacts],
    )

    local_deployments = list(deploy_graph.local_deployments)
    local_runtime_aliases = list(deploy_graph.local_runtime_aliases)

    raw_runtime_ids = runtime_graph.root_ids.to_list()
    if len(raw_runtime_ids) != 1:
        fail("local Quarkus extension '{}' runtime must have one graph root".format(target.label))
    local_runtime_aliases.append({"rawTargetId": raw_runtime_ids[0], "targetId": str(target.label)})

    raw_deployment_ids = deploy_graph.root_ids.to_list()
    if len(raw_deployment_ids) != 1:
        fail("local Quarkus extension '{}' deployment must have one graph root".format(target.label))
    local_runtime_aliases.append({"rawTargetId": raw_deployment_ids[0], "targetId": packaged_deployment_id})

    local_deployments.append({
        "coordinate": extension.group_id + ":" + extension.artifact_id + "-deployment::jar:" + extension.version,
        "targetId": packaged_deployment_id,
    })

    return struct(
        direct_artifacts = direct_artifacts,
        direct_fragments = direct_fragments,
        extra_deployment_artifacts = extra_deployment_artifacts,
        extra_deployment_fragments = extra_deployment_fragments,
        extra_transitive_artifacts = runtime_graph.artifacts,
        extra_transitive_coordinate_keys = runtime_graph.coordinate_keys,
        extra_transitive_fragments = runtime_graph.fragments,
        local_deployments = local_deployments,
        local_runtime_aliases = local_runtime_aliases,
        root_edges = root_edges,
        root_ids = [str(target.label)],
    )

def _application_model_aspect_impl(target, ctx):
    child_graphs, edges = _standard_child_graphs(ctx)
    transitive_fragments = [graph.fragments for graph in child_graphs]
    transitive_artifacts = [graph.artifacts for graph in child_graphs]
    transitive_coordinate_keys = [graph.coordinate_keys for graph in child_graphs]
    transitive_maven_artifacts = [graph.maven_artifacts for graph in child_graphs]
    direct_maven_artifacts = []
    deployment_fragments = [graph.deployment_fragments for graph in child_graphs]
    deployment_artifacts = [graph.deployment_artifacts for graph in child_graphs]
    local_deployments = []
    local_runtime_aliases = []
    for graph in child_graphs:
        local_deployments.extend(graph.local_deployments)
        local_runtime_aliases.extend(graph.local_runtime_aliases)

    direct_fragments = []
    direct_artifacts = []
    direct_coordinate_keys = []
    direct_workspace_outputs = []
    root_ids = []
    root_edges = []
    if JavaInfo in target and QuarkusExtensionInfo in target:
        facts = _extension_target_facts(ctx, target)
        extension = target[QuarkusExtensionInfo]
        direct_coordinate_keys.append(_coordinate_key(extension.group_id, extension.artifact_id))
        direct_fragments.extend(facts.direct_fragments)
        direct_artifacts.extend(facts.direct_artifacts)
        root_edges = facts.root_edges
        root_ids.extend(facts.root_ids)

        # Keep the raw runtime root fragment as workspace/source provenance.
        # The Java assembler joins it to the packaged extension via
        # local_runtime_aliases without materializing a phantom dependency.
        transitive_fragments.append(facts.extra_transitive_fragments)
        transitive_artifacts.append(facts.extra_transitive_artifacts)
        transitive_coordinate_keys.append(facts.extra_transitive_coordinate_keys)
        transitive_maven_artifacts.extend([
            graph.maven_artifacts
            for graph in _graphs_for_attr(ctx, "runtime") + _graphs_for_attr(ctx, "deployment")
        ])
        deployment_fragments.append(facts.extra_deployment_fragments)
        deployment_artifacts.append(facts.extra_deployment_artifacts)
        local_deployments.extend(facts.local_deployments)
        local_runtime_aliases.extend(facts.local_runtime_aliases)
    elif JavaInfo in target:
        direct_coordinate_keys.extend(_maven_coordinate_keys(ctx))
        root_edges = edges
        runtime_outputs = target[JavaInfo].runtime_output_jars
        for coordinate in _maven_coordinates(ctx):
            if len(runtime_outputs) == 1:
                direct_maven_artifacts.append((maven_repository_path(coordinate), runtime_outputs[0]))
        workspace_outputs = _canonical_workspace_output(ctx, target, runtime_outputs)
        direct_fragments.append(_target_fragment(
            ctx,
            target,
            edges,
            output_directories = workspace_outputs,
        ))
        direct_artifacts.extend(runtime_outputs)
        direct_artifacts.extend(workspace_outputs)
        direct_artifacts.extend(_workspace_inputs(ctx))
        direct_workspace_outputs = workspace_outputs
        root_ids.append(str(target.label))
    else:
        for graph in child_graphs:
            root_ids.extend(graph.root_ids.to_list())

    return [
        QuarkusBazelTargetGraphInfo(
            artifacts = depset(direct = direct_artifacts, transitive = transitive_artifacts),
            coordinate_keys = depset(direct = direct_coordinate_keys, transitive = transitive_coordinate_keys),
            maven_artifacts = depset(direct = direct_maven_artifacts, transitive = transitive_maven_artifacts),
            deployment_artifacts = depset(transitive = deployment_artifacts),
            deployment_fragments = depset(transitive = deployment_fragments),
            fragments = depset(direct = direct_fragments, transitive = transitive_fragments),
            local_deployments = local_deployments,
            local_runtime_aliases = local_runtime_aliases,
            root_edges = root_edges,
            root_ids = depset(root_ids),
            transitive_artifacts = depset(transitive = transitive_artifacts),
            transitive_fragments = depset(transitive = transitive_fragments),
            workspace_outputs = direct_workspace_outputs,
        ),
    ]

quarkus_application_model_aspect = aspect(
    implementation = _application_model_aspect_impl,
    attr_aspects = ["deps", "runtime_deps", "exports", "runtime", "deployment"],
    attrs = {
        "_workspace_classes_merger": attr.label(
            default = Label("//quarkifier:workspace_classes_merger"),
            cfg = "exec",
            executable = True,
        ),
    },
)

def _collect_graph_depset(deps, field):
    return depset(transitive = [
        getattr(dep[QuarkusBazelTargetGraphInfo], field)
        for dep in deps
        if QuarkusBazelTargetGraphInfo in dep
    ])

def collect_model_fragments(deps):
    """Collects runtime application-model fragments from direct deps."""
    return _collect_graph_depset(deps, "fragments")

def collect_model_artifacts(deps):
    """Collects artifact inputs referenced by runtime model fragments."""
    return _collect_graph_depset(deps, "artifacts")

def collect_deployment_model_fragments(deps):
    """Collects local-extension deployment graph fragments."""
    return _collect_graph_depset(deps, "deployment_fragments")

def collect_deployment_model_artifacts(deps):
    """Collects artifacts referenced by local deployment fragments."""
    return _collect_graph_depset(deps, "deployment_artifacts")

def collect_all_model_artifacts(deps):
    """Collects every artifact path that may be referenced by the assembled model."""
    return depset(transitive = [
        collect_model_artifacts(deps),
        collect_deployment_model_artifacts(deps),
    ])

def has_maven_artifact(deps, group_id, artifact_id):
    """Checks whether the resolved dependency graph contains a Maven artifact.

    Args:
        deps: Direct dependencies carrying application-model graph providers.
        group_id: Maven groupId to match.
        artifact_id: Maven artifactId to match.

    Returns:
        True when the graph contains the requested groupId:artifactId.
    """
    coordinate_key = _coordinate_key(group_id, artifact_id)
    return coordinate_key in _collect_graph_depset(deps, "coordinate_keys").to_list()

def unique_mappings(mapping_lists, key_field, value_field, label):
    """Deduplicates mappings, failing for a key mapped to two values.

    Args:
        mapping_lists: Lists of mapping dicts.
        key_field: Dict key used for deduplication.
        value_field: Dict key whose value is checked for conflicts.
        label: Human-readable label for error messages.

    Returns:
        A list of unique mapping dicts.
    """
    result = []
    seen = {}
    for mappings in mapping_lists:
        for item in mappings:
            key = item[key_field]
            value = item[value_field]
            if key in seen and seen[key] != value:
                fail("{} '{}' maps to multiple targets".format(label, key))
            if key not in seen:
                seen[key] = value
                result.append(item)
    return result

def _graph_mappings(deps, field):
    return [
        getattr(dep[QuarkusBazelTargetGraphInfo], field)
        for dep in deps
        if QuarkusBazelTargetGraphInfo in dep
    ]

def collect_local_deployments(deps):
    """Collects descriptor coordinate to local deployment root joins."""
    return unique_mappings(_graph_mappings(deps, "local_deployments"), "coordinate", "targetId", "local deployment coordinate")

def collect_local_runtime_aliases(deps):
    """Collects raw local runtime to packaged extension target aliases."""
    return unique_mappings(_graph_mappings(deps, "local_runtime_aliases"), "rawTargetId", "targetId", "local runtime target")

def model_root_ids(deps):
    """The graph node ids of the direct dependencies, in the public deps order.

    Args:
        deps: Ordered direct dependencies carrying application-model graph providers.

    Returns:
        The root ids, each once.
    """
    return unique([
        root_id
        for dep in deps
        if QuarkusBazelTargetGraphInfo in dep
        for root_id in dep[QuarkusBazelTargetGraphInfo].root_ids.to_list()
    ])

def write_model_roots_file(ctx, name, root_ids):
    """Writes the model's root ids.

    Args:
        ctx: Rule context used to declare and write the roots file.
        name: The model's name, which prefixes the file's.
        root_ids: The root ids, in order.

    Returns:
        The declared application-model roots JSON file.
    """
    output = ctx.actions.declare_file(name + ".quarkus-roots-v1.json")
    content = json.encode({
        "applicationLabel": str(ctx.label),
        "rootIds": root_ids,
        "schemaVersion": "quarkus-bazel-roots-v1",
    }) + "\n"
    ctx.actions.write(output = output, content = content)
    return output
