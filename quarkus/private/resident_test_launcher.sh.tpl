#!/usr/bin/env bash
set -euo pipefail

RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"
RUNFILES_DIR=$(cd "$RUNFILES_DIR" && pwd)
WORKSPACE_DIR="${RUNFILES_DIR}/%{workspace}"
JAVA="${WORKSPACE_DIR}/%{java_home}/bin/java"
TOOL_JAR="${WORKSPACE_DIR}/%{tool_jar}"
WORKER_JAR="${WORKSPACE_DIR}/%{worker_jar}"
WORKER_MAIN=com.clementguillot.quarkifier.testing.runtime.GuestTestWorker
IDENTITY=$(cat "${WORKSPACE_DIR}/%{identity}")
# Everything the runtimes copy out of the action's workspace is held in RAM, on a ramfs mounted
# here once per guest: their runfiles, the staged copies of the dev modules, and the sessions,
# whose generations hard-link those copies and so must be on the same file system.
RUNTIMES_ROOT=/tmp/rules-quarkus
# The key is a declared Bazel output covering what the runtime's JVM keeps: its JDK, its flags and
# its system classpath. A missing VM snapshot simply leaves no socket, and follows the same
# cold-start path.
RUNTIME_DIR="$RUNTIMES_ROOT/${IDENTITY}"
ENDPOINT="${RUNTIME_DIR}/worker.sock"
# The runtimes' runfiles outlive each runtime: every action synchronizes them to its own files,
# copying only those whose digest changed (test-runtime --synchronize-runtime-runfiles).
RETAINED_RUNFILES_DIR="$RUNTIMES_ROOT/runfiles"
RETAINED_WORKSPACE_DIR="$RETAINED_RUNFILES_DIR/%{workspace}"
%{runfiles_env}
# The runtime key covers the JDK and the worker, so once a runtime for this key runs, or this
# action has synchronized the runtime's runfiles, their staged copies in RAM are this action's own
# files, and the launcher's JVMs read them from there rather than from the action's workspace.
RETAINED_JAVA="$RETAINED_WORKSPACE_DIR/%{java_home}/bin/java"
# The worker and the Quarkifier run their file operations in StructuredTaskScope, a preview API in
# Java 25, so every JVM running either enables preview features.
WORKER_JVM_FLAGS=(-XX:+UseCompactObjectHeaders --enable-preview)
ACTION_GUEST_TEST_WORKER=("$JAVA" "${WORKER_JVM_FLAGS[@]}" -cp "$WORKER_JAR" "$WORKER_MAIN")
RETAINED_GUEST_TEST_WORKER=(
  "$RETAINED_JAVA" "${WORKER_JVM_FLAGS[@]}" -cp "$RETAINED_WORKSPACE_DIR/%{worker_jar}" "$WORKER_MAIN"
)

if [ -z "${TEST_TMPDIR:-}" ]; then
  echo "ERROR: TEST_TMPDIR is not set; Quarkus tests run through 'bazel test'" >&2
  exit 1
fi

# UTC with milliseconds, as the Quarkus log and the snapshotter's log time their own lines.
log_launcher_phase() {
  echo "$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ) $*"
}

# A guest executes one test action at a time and keeps one runtime: every other runtime is
# terminated, not shut down. A recorded pid is killed only while it still runs that runtime's jar,
# so a stale pid file never kills an unrelated process.
recorded_runtime_is_running() {
  local runtime_dir=$1
  [ -f "$runtime_dir/worker.pid" ] &&
    tr '\0' ' ' <"/proc/$(cat "$runtime_dir/worker.pid")/cmdline" 2>/dev/null |
      grep -qF -- "$runtime_dir/test-mode-runtime.jar"
}

terminate_recorded_runtime() {
  local runtime_dir=$1
  if recorded_runtime_is_running "$runtime_dir"; then
    log_launcher_phase "Quarkus test launcher: terminating runtime $(basename "$runtime_dir")"
    kill -KILL "$(cat "$runtime_dir/worker.pid")"
  fi
}

# The runtime binds its endpoint before it reads requests, and connections made in between wait in
# the listener's backlog, so this key's runtime can take the action's request once its endpoint is
# bound and its recorded pid still runs its jar. A resumed VM snapshot resumes the runtime with it.
runtime_is_serving() {
  [ -S "$ENDPOINT" ] && recorded_runtime_is_running "$RUNTIME_DIR"
}

if ! awk -v root="$RUNTIMES_ROOT" '$2 == root && $3 == "ramfs" {found = 1} END {exit !found}' /proc/mounts; then
  # The mount hides what an earlier launcher left on disk there, so a runtime that is still
  # running from it is terminated first.
  for replaced_runtime_dir in "$RUNTIMES_ROOT"/*/; do
    terminate_recorded_runtime "${replaced_runtime_dir%/}"
  done
  log_launcher_phase "Quarkus test launcher: mounting a ramfs at $RUNTIMES_ROOT"
  mkdir -p "$RUNTIMES_ROOT"
  mount -t ramfs ramfs "$RUNTIMES_ROOT"
fi
# The guest's processors and the mount the action's runfiles are read from bound how fast a
# runtime's runfiles are copied.
log_launcher_phase "Quarkus test launcher: $(nproc) processors; runfiles read from $PWD on $(findmnt --noheadings --output TARGET,SOURCE,FSTYPE,OPTIONS --target "$PWD"); runtime $IDENTITY"

# Only the resident JVM survives the action. Its digest-based staging reads packed artifacts
# here while preparing the request, then releases the image before workspace recycling.
AUGMENTATION_INPUTS_DIR=/tmp/quarkus-action-augmentation
if [ -n "%{augmentation_inputs}" ]; then
  mkdir -p "$AUGMENTATION_INPUTS_DIR"
  mount -t squashfs -o loop,ro "$WORKSPACE_DIR/%{augmentation_inputs}" "$AUGMENTATION_INPUTS_DIR"
  TOOL_JAR="$AUGMENTATION_INPUTS_DIR/%{workspace}/%{tool_jar}"
  WORKER_JAR="$AUGMENTATION_INPUTS_DIR/%{workspace}/%{worker_jar}"
  ACTION_GUEST_TEST_WORKER=("$JAVA" "${WORKER_JVM_FLAGS[@]}" -cp "$WORKER_JAR" "$WORKER_MAIN")
  trap 'umount "$AUGMENTATION_INPUTS_DIR"' EXIT
fi

# Retained containers use guest-owned backing files, not the action's workspace device.
DEV_SERVICES_SCRIPT="%{dev_services_script}"
if [ -n "$DEV_SERVICES_SCRIPT" ]; then
  source "$RUNFILES_DIR/$DEV_SERVICES_SCRIPT"
  start_dev_services retained
fi

# Where this action's runfiles hold each artifact the model names at its exec path.
ARTIFACT_PATHS_FILE=$(mktemp "$TEST_TMPDIR/artifact-paths.XXXXXX")
CP_PREFIX="${WORKSPACE_DIR}/" awk \
  'BEGIN{FS="\t"; OFS=FS; p=ENVIRON["CP_PREFIX"]} NF==2 {$2=p $2; print}' \
  < "${WORKSPACE_DIR}/%{artifact_paths_file}" > "$ARTIFACT_PATHS_FILE"
REQUEST_FILE=$(mktemp "$TEST_TMPDIR/test-mode-request.XXXXXX")
# Firecracker unmounts /workspace after each action and recycles no VM whose workspace is still
# busy, so the resident JDK and class loaders must never hold its files: test-runtime synchronizes
# the runtime's runfiles to this action's, dereferencing runfiles links: the JDK, the model
# artifacts that are not dev modules, the jars of the runtime's system class path, the worker and
# the data, and the session's dev modules, whose staged copies the session's generations link.
TEST_RUNTIME_ARGS=(
  -XX:+UseCompactObjectHeaders
  --enable-preview
  -Djava.util.logging.manager=org.jboss.logmanager.LogManager
  -jar "$TOOL_JAR" resident-test-runtime
  --runtime-dir "$RUNTIME_DIR"
  --application-model "${WORKSPACE_DIR}/%{model_file}"
  --session-plan "${WORKSPACE_DIR}/%{test_session_plan}"
  --artifact-paths-file "$ARTIFACT_PATHS_FILE"
  --action-runfiles "$RUNFILES_DIR"
  --runtime-runfiles "$RETAINED_RUNFILES_DIR"
  --app-name "%{app_name}"
  --build-properties-file "${WORKSPACE_DIR}/%{build_properties_file}"
  --dev-module-digests "${WORKSPACE_DIR}/%{dev_module_digests}"
  --synchronize-runtime-runfiles "${WORKSPACE_DIR}/%{runtime_staged_file_digests}"
  --request-output "$REQUEST_FILE"
)
if [ -n "%{augmentation_inputs}" ]; then
  TEST_RUNTIME_ARGS+=(--augmentation-runfiles "$AUGMENTATION_INPUTS_DIR")
fi

# Other repositories' files are reached through the main repository's directory ("_main/../"),
# which must exist even when the runtime reads no file of the main repository.
mkdir -p "$RETAINED_WORKSPACE_DIR"
# The runfiles library resolves apparent repository names through the tree's repository mapping.
if [ -f "$RUNFILES_DIR/_repo_mapping" ]; then
  cp -L "$RUNFILES_DIR/_repo_mapping" "$RETAINED_RUNFILES_DIR/_repo_mapping"
fi

REPLACED_RUNTIME_DIRS=()
if ! runtime_is_serving; then
  for replaced_runtime_dir in "$RUNTIMES_ROOT"/*/; do
    replaced_runtime_dir=${replaced_runtime_dir%/}
    if [ ! -d "$replaced_runtime_dir" ] || [ "$replaced_runtime_dir" = "$RETAINED_RUNFILES_DIR" ]; then
      continue
    fi
    terminate_recorded_runtime "$replaced_runtime_dir"
    if [ "$replaced_runtime_dir" != "$RUNTIME_DIR" ]; then
      REPLACED_RUNTIME_DIRS+=("$replaced_runtime_dir")
    fi
  done
  # The replaced runtimes' directories are deleted while this one starts and its tests run.
  if [ "${#REPLACED_RUNTIME_DIRS[@]}" -gt 0 ]; then
    "${ACTION_GUEST_TEST_WORKER[@]}" delete-runtimes "${REPLACED_RUNTIME_DIRS[@]}" &
    REPLACED_RUNTIME_REMOVAL=$!
  fi
  if [ -e "$RUNTIME_DIR" ]; then
    "${ACTION_GUEST_TEST_WORKER[@]}" delete-runtimes "$RUNTIME_DIR"
  fi
  mkdir -p "$RUNTIME_DIR/tmp" "$RUNTIME_DIR/sessions"
  RUNTIME_JAR="$RUNTIME_DIR/test-mode-runtime.jar"
  log_launcher_phase "Quarkus test launcher: synchronizing runtime runfiles and preparing the session and runtime jar"
  "$JAVA" "${TEST_RUNTIME_ARGS[@]}" \
    --runtime-jar-output "$RUNTIME_JAR" \
    --runtime-class-path-file "${WORKSPACE_DIR}/%{runtime_class_path}" \
    --worker-jar "$RETAINED_WORKSPACE_DIR/%{worker_jar}" \
    --worker-main-class "$WORKER_MAIN"
  (
    cd "$RUNTIME_DIR"
    export RUNFILES_DIR="$RETAINED_RUNFILES_DIR"
    export JAVA_RUNFILES="$RUNFILES_DIR"
    export TEST_SRCDIR="$RUNFILES_DIR"
    export TEST_TMPDIR="$RUNTIME_DIR/tmp"
    export TEST_UNDECLARED_OUTPUTS_DIR="$RUNTIME_DIR/outputs"
    unset RUNFILES_MANIFEST_FILE TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR XML_OUTPUT_FILE
    # The runtime's own flags, then the declared build properties and the test's flags, which the
    # runtime key covers (quarkus_test_impl.bzl's _TEST_RUNTIME_JVM_FLAGS).
    exec setsid "$RETAINED_WORKSPACE_DIR/%{java_home}/bin/java" \
      %{runtime_jvm_flags} \
      -jar "$RUNTIME_JAR" serve "$ENDPOINT" "$RUNTIME_DIR"
  ) </dev/null >"$RUNTIME_DIR/worker.log" 2>&1 &
  worker_pid=$!
  echo "$worker_pid" >"$RUNTIME_DIR/worker.pid"
  log_launcher_phase "Quarkus test launcher: starting runtime JVM pid=$worker_pid"
  # The runtime binds its endpoint before it reads requests, and connections made in between wait in
  # the listener's backlog, so the bound socket alone means it can take this action's request. The
  # runtime directory was created empty, so no earlier runtime's socket file is there.
  deadline=$((SECONDS + 120))
  until [ -S "$ENDPOINT" ]; do
    if ! kill -0 "$worker_pid" 2>/dev/null || [ "$SECONDS" -ge "$deadline" ]; then
      cat "$RUNTIME_DIR/worker.log" >&2
      echo "ERROR: Quarkus test-mode runtime did not start" >&2
      exit 1
    fi
    sleep 0.05
  done
  log_launcher_phase "Quarkus runtime started: $IDENTITY"
  RUNTIME_REUSE_RESULT=started
  RUNTIME_REUSED=false
else
  log_launcher_phase "Quarkus test launcher: synchronizing runtime runfiles and preparing the session"
  "$RETAINED_JAVA" "${TEST_RUNTIME_ARGS[@]}"
  log_launcher_phase "Quarkus runtime reused: $IDENTITY pid=$(cat "$RUNTIME_DIR/worker.pid")"
  RUNTIME_REUSE_RESULT=reused
  RUNTIME_REUSED=true
fi
SESSION_OPERATION=$(sed -n 's/^operation=//p' "$REQUEST_FILE")

# Bazel uploads this directory as test artifacts, independently of console output.
if [ -n "${TEST_UNDECLARED_OUTPUTS_DIR:-}" ]; then
  mkdir -p "$TEST_UNDECLARED_OUTPUTS_DIR"
  printf 'reused: %s\nresult: %s\nsession: %s\nruntime identity: %s\n' \
    "$RUNTIME_REUSED" "$RUNTIME_REUSE_RESULT" "$SESSION_OPERATION" "$IDENTITY" >"$TEST_UNDECLARED_OUTPUTS_DIR/runtime-reuse.txt"
fi

# Bazel's test setup concatenates .part files into its explicitly declared
# test.outputs_manifest/ANNOTATIONS action output (plain text, never zipped).
if [ -n "${TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR:-}" ]; then
  mkdir -p "$TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR"
  printf 'runtime-reuse.txt\nreused: %s\nresult: %s\nsession: %s\nruntime identity: %s\n' \
    "$RUNTIME_REUSED" "$RUNTIME_REUSE_RESULT" "$SESSION_OPERATION" "$IDENTITY" >"$TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR/runtime-reuse.part"
fi

REPORTS_DIR=$(mktemp -d "$TEST_TMPDIR/junit-reports.XXXXXX")
# The resident JVM writes Quarkus's logs and test console to its own log, which outlives this
# action; this request's part of it is shown in the action's log once the request ends, which is
# when Bazel receives the action's output.
RUNTIME_LOG_OFFSET=$(stat -c %s "$RUNTIME_DIR/worker.log")
print_request_runtime_log() {
  tail -c "+$((RUNTIME_LOG_OFFSET + 1))" "$RUNTIME_DIR/worker.log"
}
# An action that outlives its timeout is sent SIGTERM before it is killed: have the resident JVM
# print its threads, and show everything it logged during this request.
print_runtime_thread_dump() {
  kill -QUIT "$(cat "$RUNTIME_DIR/worker.pid")"
  sleep 2
  echo "Quarkus test-mode runtime log of this request, with its thread dump:" >&2
  print_request_runtime_log >&2
  exit 143
}
trap print_runtime_thread_dump TERM
set +e
# In the background, so that the TERM trap runs while the request is waited for.
"${RETAINED_GUEST_TEST_WORKER[@]}" execute "$ENDPOINT" \
  --request "$REQUEST_FILE" \
  --selection %{test_selection} \
  --reports-dir "$REPORTS_DIR" &
wait "$!"
FINAL_EXIT=$?
trap - TERM
print_request_runtime_log
# A runtime that ended during the request leaves the request unanswered; say how it ended. The
# action that started the runtime is its parent and has its exit status.
RUNTIME_PID=$(cat "$RUNTIME_DIR/worker.pid")
if ! kill -0 "$RUNTIME_PID" 2>/dev/null; then
  if [ "$RUNTIME_REUSED" = false ]; then
    wait "$RUNTIME_PID"
    log_launcher_phase "Quarkus test launcher: runtime JVM pid=$RUNTIME_PID exited with status $?"
  else
    log_launcher_phase "Quarkus test launcher: runtime JVM pid=$RUNTIME_PID has exited"
  fi
fi
log_launcher_phase "Quarkus test launcher: request finished with exit $FINAL_EXIT"
if [ -n "${REPLACED_RUNTIME_REMOVAL:-}" ]; then
  wait "$REPLACED_RUNTIME_REMOVAL"
fi
set -e

source "${WORKSPACE_DIR}/%{reports_helper}"
if [ -n "${XML_OUTPUT_FILE:-}" ] && ! _write_bazel_test_xml "$XML_OUTPUT_FILE" "$REPORTS_DIR"; then
  echo "ERROR: Failed to write Bazel JUnit XML report" >&2
  if [ "$FINAL_EXIT" -eq 0 ]; then FINAL_EXIT=1; fi
fi
rm -rf "$REPORTS_DIR"
exit "$FINAL_EXIT"
