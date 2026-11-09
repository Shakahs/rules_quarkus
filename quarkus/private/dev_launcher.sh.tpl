#!/usr/bin/env bash
set -euo pipefail

# Ensure cleanup runs on all exit conditions including errors and signals
cleanup() {
    rm -rf "${OUTPUT_DIR:-}"
    rm -f "${ABS_APP_CP_FILE:-}" "${ABS_CORE_DEPLOY_CP_FILE:-}" "${ABS_LOCAL_APP_JARS_FILE:-}"
}
trap cleanup EXIT ERR TERM INT QUIT ABRT

RUNFILES_DIR="${RUNFILES_DIR:-${BASH_SOURCE[0]}.runfiles}"

# Resolve paths relative to runfiles
JAVA="${RUNFILES_DIR}/%{workspace}/%{java_home}/bin/java"
TOOL_JAR="${RUNFILES_DIR}/%{workspace}/%{tool_jar}"
APP_CP_FILE="${RUNFILES_DIR}/%{workspace}/%{app_cp_file}"
BUILD_PROPERTIES_FILE="${RUNFILES_DIR}/%{workspace}/%{build_properties_file}"
CORE_DEPLOY_CP_FILE="${RUNFILES_DIR}/%{workspace}/%{core_deploy_cp_file}"
LOCAL_APP_JARS_FILE="${RUNFILES_DIR}/%{workspace}/%{local_app_jars_file}"
MODEL_FILE="${RUNFILES_DIR}/%{workspace}/%{model_file}"
PROJECT_FILES_FILE="${RUNFILES_DIR}/%{workspace}/%{project_files_file}"
MAIN_CLASS=%{main_class}

# The continuous tests run inside the dev JVM, so their environment is its environment. A value
# naming a data file names it below the runfiles tree, as the test launcher exports it.
CONTINUOUS_TEST_MODEL="%{continuous_test_model}"
CONTINUOUS_TEST_JVM_FLAGS_FILE="%{continuous_test_jvm_flags_file}"
WORKSPACE_DIR="${RUNFILES_DIR}/%{workspace}"
%{continuous_test_environment}

# The container services dev mode runs beside (quarkus_dev_services): their images, loaded into this
# machine's container runtime by their loaders, and their variables, which
# the application's Dev Services start on this machine's Docker, and the name of the Compose project
# its continuous tests find.
DEV_SERVICES_SCRIPT="%{dev_services_script}"
if [ -n "$DEV_SERVICES_SCRIPT" ]; then
  source "$RUNFILES_DIR/$DEV_SERVICES_SCRIPT"
  load_dev_service_images
  export_dev_service_compose_project
fi

# Build absolute-path classpath files for quarkifier (avoids E2BIG on Linux).
# Each entry in the source files is prefixed with the runfiles directory.
_prefix_cp_to_file() {
  local src="$1" dest="$2"
  # Prefix every colon-separated entry in one pass. The prefix is passed via
  # the environment: ENVIRON values are byte-exact, whereas awk -v would
  # reinterpret backslash escape sequences in the value.
  CP_PREFIX="${RUNFILES_DIR}/%{workspace}/" awk \
    'BEGIN{FS=":"; OFS=":"; p=ENVIRON["CP_PREFIX"]} {for(i=1;i<=NF;i++) $i=p $i; print}' \
    < "$src" > "$dest"
}

ABS_APP_CP_FILE=$(mktemp)
ABS_CORE_DEPLOY_CP_FILE=$(mktemp)
ABS_LOCAL_APP_JARS_FILE=$(mktemp)

_prefix_cp_to_file "$APP_CP_FILE" "$ABS_APP_CP_FILE"
_prefix_cp_to_file "$CORE_DEPLOY_CP_FILE" "$ABS_CORE_DEPLOY_CP_FILE"
_prefix_cp_to_file "$LOCAL_APP_JARS_FILE" "$ABS_LOCAL_APP_JARS_FILE"

# Read source directories for hot-reload
SOURCE_DIRS_FILE="${RUNFILES_DIR}/%{workspace}/%{source_dirs_file}"
SOURCE_DIRS=""
if [ -f "$SOURCE_DIRS_FILE" ]; then
    SOURCE_DIRS=$(cat "$SOURCE_DIRS_FILE")
fi

# Read the directories the hot-reload watcher observes. These are the source roots of
# every language Bazel compiles, which is a superset of the source dirs above: those are
# what Quarkus is told its sources are, and Quarkus compiles only Java itself.
WATCH_DIRS_FILE="${RUNFILES_DIR}/%{workspace}/%{watch_dirs_file}"
WATCH_DIRS=""
if [ -f "$WATCH_DIRS_FILE" ]; then
    WATCH_DIRS=$(cat "$WATCH_DIRS_FILE")
fi

# Read resource directories
RESOURCE_DIRS_FILE="${RUNFILES_DIR}/%{workspace}/%{resource_dirs_file}"
RESOURCE_DIRS=""
if [ -f "$RESOURCE_DIRS_FILE" ]; then
    RESOURCE_DIRS=$(cat "$RESOURCE_DIRS_FILE")
fi

# Read the Bazel targets the hot-reload watcher rebuilds
BAZEL_TARGETS_FILE="${RUNFILES_DIR}/%{workspace}/%{bazel_targets_file}"
BAZEL_TARGETS=""
if [ -f "$BAZEL_TARGETS_FILE" ]; then
    BAZEL_TARGETS=$(cat "$BAZEL_TARGETS_FILE")
fi

CODEGEN_INPUT_DIRS_FILE="${RUNFILES_DIR}/%{workspace}/%{codegen_input_dirs_file}"
CODEGEN_INPUT_DIRS=""
if [ -f "$CODEGEN_INPUT_DIRS_FILE" ]; then
    CODEGEN_INPUT_DIRS=$(cat "$CODEGEN_INPUT_DIRS_FILE")
fi

# Create the output dir with a unique prefix for security
OUTPUT_DIR=$(mktemp -d "${TMPDIR:-/tmp}/quarkus_dev_output_XXXXXX")

# Resolve absolute paths for hot-reload if source dirs are available
WORKSPACE_ROOT="${BUILD_WORKSPACE_DIRECTORY:-$(pwd)}"

# Resolve the bazel binary once: dev mode runs with a sanitized PATH in some
# setups, and bazelisk-only installs have no `bazel` shim.
BAZEL_BIN=$(command -v bazel || command -v bazelisk || echo bazel)
# Run `bazel info` from the real workspace so it attaches to the user's
# existing Bazel server instead of spawning a throwaway one from runfiles cwd.
BAZEL_EXEC_ROOT=$(cd "$WORKSPACE_ROOT" && "$BAZEL_BIN" info execution_root 2>/dev/null || printf '%s' "$WORKSPACE_ROOT")
# The model contains Bazel exec paths. Resolve the model's runfiles symlink to
# recover the exact execution root that produced it; this also works when the
# outer `bazel run` used a non-default --output_base. That execution root's output
# base (<output base>/execroot/<workspace>) is where the hot-reload rebuild runs,
# so that it rewrites the outputs the application runs from.
MODEL_REAL=$(realpath "$MODEL_FILE")
BAZEL_OUTPUT_BASE=""
case "$MODEL_REAL" in
  */bazel-out/*)
    MODEL_EXEC_ROOT="${MODEL_REAL%%/bazel-out/*}"
    BAZEL_OUTPUT_BASE="${MODEL_EXEC_ROOT%/execroot/*}"
    ;;
  *) MODEL_EXEC_ROOT="$BAZEL_EXEC_ROOT" ;;
esac
HOT_RELOAD_ARGS=()
RESOURCES_VALUE=""
CODEGEN_INPUT_DIRS_VALUE=""

# Prefixing helper: accumulate into an array (O(1) append) and join once.
# String accumulation in a loop is quadratic in bash and takes minutes on
# large entry counts (many local workspace jars).
_join_comma() {
  local IFS=','
  printf '%s' "$*"
}

# Resolve the dev_project_files pairs: each output's path under the execution root, which
# a hot-reload rebuild rewrites, to the workspace directory the quarkifier mirrors it into.
PROJECT_FILES_VALUE=""
if [ -s "$PROJECT_FILES_FILE" ]; then
    PF_ABS=()
    while IFS=$'\t' read -r pf_output pf_dir; do
        PF_ABS+=("${MODEL_EXEC_ROOT}/${pf_output}=${WORKSPACE_ROOT}/${pf_dir}")
    done < "$PROJECT_FILES_FILE"
    PROJECT_FILES_VALUE=$(_join_comma "${PF_ABS[@]}")
fi

# Resolve resource dirs to absolute paths, keeping only ones that exist
if [ -n "$RESOURCE_DIRS" ]; then
    RD_ABS=()
    IFS=',' read -ra RD_ENTRIES <<< "$RESOURCE_DIRS"
    for rd in "${RD_ENTRIES[@]}"; do
        abs_rd="${WORKSPACE_ROOT}/${rd}"
        if [ -d "$abs_rd" ]; then
            RD_ABS+=("$abs_rd")
        fi
    done
    if [ "${#RD_ABS[@]}" -gt 0 ]; then
        RESOURCES_VALUE=$(_join_comma "${RD_ABS[@]}")
    fi
fi

if [ -n "$CODEGEN_INPUT_DIRS" ]; then
    CG_ABS=()
    IFS=',' read -ra CG_ENTRIES <<< "$CODEGEN_INPUT_DIRS"
    for cg in "${CG_ENTRIES[@]}"; do
        CG_ABS+=("${WORKSPACE_ROOT}/${cg}")
    done
    CODEGEN_INPUT_DIRS_VALUE=$(_join_comma "${CG_ABS[@]}")
fi

if [ -n "$BAZEL_TARGETS" ] && { [ -n "$SOURCE_DIRS" ] || [ -n "$WATCH_DIRS" ] || [ -n "$CODEGEN_INPUT_DIRS_VALUE" ]; }; then
    # Resolve source dirs to absolute paths
    ABS_SOURCE_DIRS=""
    if [ -n "$SOURCE_DIRS" ]; then
        SD_ABS=()
        IFS=',' read -ra SD_ENTRIES <<< "$SOURCE_DIRS"
        for sd in "${SD_ENTRIES[@]}"; do
            SD_ABS+=("${WORKSPACE_ROOT}/${sd}")
        done
        ABS_SOURCE_DIRS=$(_join_comma "${SD_ABS[@]}")
    fi

    # Resolve watch dirs to absolute paths
    ABS_WATCH_DIRS=""
    if [ -n "$WATCH_DIRS" ]; then
        WD_ABS=()
        IFS=',' read -ra WD_ENTRIES <<< "$WATCH_DIRS"
        for wd in "${WD_ENTRIES[@]}"; do
            WD_ABS+=("${WORKSPACE_ROOT}/${wd}")
        done
        ABS_WATCH_DIRS=$(_join_comma "${WD_ABS[@]}")
    fi

    HOT_RELOAD_ARGS=(
      "--bazel-targets" "$BAZEL_TARGETS"
    )
    if [ -n "$ABS_WATCH_DIRS" ]; then
        HOT_RELOAD_ARGS+=("--watch-dirs" "$ABS_WATCH_DIRS")
    fi
    if [ -n "$ABS_SOURCE_DIRS" ]; then
        HOT_RELOAD_ARGS+=("--source-dirs" "$ABS_SOURCE_DIRS")
    fi
fi

# Use a JDK @argfile to pass all java arguments, avoiding E2BIG.
# This keeps the actual execve argv to just: java @argfile
# JDK argfile tokenizes on whitespace; values with spaces must be double-quoted,
# and backslash/double-quote must be escaped inside the quotes.
_q() {
  local v="$1"
  v="${v//\\/\\\\}"
  v="${v//\"/\\\"}"
  printf '"%s"\n' "$v"
}

_JAVA_ARGFILE=$(mktemp "${OUTPUT_DIR}/quarkus_dev_args_XXXXXX")
{
  echo "-XX:+UseCompactObjectHeaders"
  echo "--enable-preview"
  echo "-Djava.util.logging.manager=org.jboss.logmanager.LogManager"
  _q "-jar"
  _q "$TOOL_JAR"
  echo "augmentation"
  echo "--application-classpath-file"
  _q "$ABS_APP_CP_FILE"
  echo "--local-app-jars-file"
  _q "$ABS_LOCAL_APP_JARS_FILE"
  echo "--application-model"
  _q "$MODEL_FILE"
  echo "--build-properties-file"
  _q "$BUILD_PROPERTIES_FILE"
  echo "--core-deployment-classpath-file"
  _q "$ABS_CORE_DEPLOY_CP_FILE"
  echo "--output-dir"
  _q "$OUTPUT_DIR"
  echo "--mode"
  echo "dev"
  echo "--app-name"
  echo "%{app_name}"
  if [ -n "$MAIN_CLASS" ]; then
    echo "--main-class"
    _q "$MAIN_CLASS"
  fi
  echo "--workspace-dir"
  _q "$WORKSPACE_ROOT"
  echo "--bazel-command"
  _q "$BAZEL_BIN"
  if [ -n "$BAZEL_OUTPUT_BASE" ]; then
    echo "--bazel-output-base"
    _q "$BAZEL_OUTPUT_BASE"
  fi
  if [ -n "$CODEGEN_INPUT_DIRS_VALUE" ]; then
    echo "--codegen-input-dirs"
    _q "$CODEGEN_INPUT_DIRS_VALUE"
  fi
  if [ -n "%{dev_build_args}" ]; then
    echo "--bazel-build-args"
    _q "%{dev_build_args}"
  fi
  if [ -n "$RESOURCES_VALUE" ]; then
    echo "--resources"
    _q "$RESOURCES_VALUE"
  fi
  if [ -n "$PROJECT_FILES_VALUE" ]; then
    echo "--project-files"
    _q "$PROJECT_FILES_VALUE"
  fi
  if [ -n "$CONTINUOUS_TEST_MODEL" ]; then
    echo "--continuous-test-model"
    _q "${WORKSPACE_DIR}/${CONTINUOUS_TEST_MODEL}"
    echo "--continuous-test-jvm-flags-file"
    _q "${WORKSPACE_DIR}/${CONTINUOUS_TEST_JVM_FLAGS_FILE}"
  fi
  for arg in ${HOT_RELOAD_ARGS[@]+"${HOT_RELOAD_ARGS[@]}"}; do
    _q "$arg"
  done
} > "$_JAVA_ARGFILE"

cd "$MODEL_EXEC_ROOT"
"$JAVA" "@$_JAVA_ARGFILE" "$@" || exit $?
