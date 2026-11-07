#!/usr/bin/env bash
set -euo pipefail

RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"
RUNFILES_DIR=$(cd "$RUNFILES_DIR" && pwd)
WORKSPACE_DIR="${RUNFILES_DIR}/%{workspace}"
%{runfiles_env}
JAVA="${WORKSPACE_DIR}/%{java_home}/bin/java"
TOOL_JAR="${WORKSPACE_DIR}/%{tool_jar}"
RUNTIME_MAIN=com.clementguillot.quarkifier.testing.runtime.TestModeRuntimeMain

# The test JVM reads everything at fixed paths, the same in the test checkpoint action and in each
# test action restoring its checkpoint: the JDK's checkpoint engine reopens the files the JVM held
# at the paths it opened them by. The runtime directory holds the session Quarkus test mode runs
# and the jar the JVM starts from; it lives in RAM, on a ramfs.
TEST_JVM_ROOT=/tmp/rules-quarkus
RUNTIME_RUNFILES_DIR="$TEST_JVM_ROOT/runfiles"
RUNTIME_WORKSPACE_DIR="$RUNTIME_RUNFILES_DIR/%{workspace}"
RUNTIME_JAVA="$RUNTIME_WORKSPACE_DIR/%{java_home}/bin/java"
RUNTIME_DIR="$TEST_JVM_ROOT/runtime"
TEST_JVM_LOG="$TEST_JVM_ROOT/test-jvm.log"

# The checkpoint action names its output directory; a test with a checkpoint restores it; any other
# test starts its JVM.
CHECKPOINT="%{checkpoint}"
if [ -n "${QUARKUS_TEST_CHECKPOINT_DIR:-}" ]; then
  LAUNCH_MODE=checkpoint
  CHECKPOINT_OUTPUT=$(realpath -m "$QUARKUS_TEST_CHECKPOINT_DIR")
  TEST_TMPDIR="${TEST_TMPDIR:-$TEST_JVM_ROOT/action-tmp}"
elif [ -n "$CHECKPOINT" ]; then
  LAUNCH_MODE=restore
  CHECKPOINT_INPUT="$WORKSPACE_DIR/$CHECKPOINT"
else
  LAUNCH_MODE=start
fi
if [ -z "${TEST_TMPDIR:-}" ]; then
  echo "ERROR: TEST_TMPDIR is not set; Quarkus tests run through 'bazel test'" >&2
  exit 1
fi

# UTC with milliseconds, as the Quarkus log and the snapshotter's log time their own lines.
log_launcher_phase() {
  echo "$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ) Quarkus test launcher: $*"
}

mkdir -p "$TEST_JVM_ROOT"
if ! awk -v root="$TEST_JVM_ROOT" '$2 == root && $3 == "ramfs" {found = 1} END {exit !found}' /proc/mounts; then
  mount -t ramfs ramfs "$TEST_JVM_ROOT"
fi
mkdir -p "$TEST_TMPDIR"
# A recycled VM still holds the previous action's runtime directory.
if mountpoint -q "$RUNTIME_RUNFILES_DIR"; then
  umount --lazy "$RUNTIME_RUNFILES_DIR"
fi
rm -rf "$RUNTIME_DIR" "$TEST_JVM_LOG"
mkdir -p "$RUNTIME_RUNFILES_DIR"
mount --bind "$RUNFILES_DIR" "$RUNTIME_RUNFILES_DIR"
log_launcher_phase "$LAUNCH_MODE; $(nproc) processors; runfiles $RUNFILES_DIR mounted at $RUNTIME_RUNFILES_DIR"
release_action_runfiles() {
  local status=$?
  umount "$RUNTIME_RUNFILES_DIR"
  exit "$status"
}
trap release_action_runfiles EXIT

# The test JVM, in the background so the TERM trap runs while it is waited for, its output in its
# log. Its environment is the action's, with the runfiles where the JVM reads them.
launch_test_jvm() {
  (
    cd "$RUNTIME_DIR"
    export RUNFILES_DIR="$RUNTIME_RUNFILES_DIR"
    export JAVA_RUNFILES="$RUNFILES_DIR"
    export TEST_SRCDIR="$RUNFILES_DIR"
    export TEST_TMPDIR="$RUNTIME_DIR/tmp"
    export TEST_UNDECLARED_OUTPUTS_DIR="$RUNTIME_DIR/outputs"
    unset RUNFILES_MANIFEST_FILE TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR XML_OUTPUT_FILE
    exec "$RUNTIME_JAVA" "$@"
  ) </dev/null >>"$TEST_JVM_LOG" 2>&1 &
  test_jvm_pid=$!
}
# An action that outlives its timeout is sent SIGTERM before it is killed: have the JVM print its
# threads, and show its log.
print_test_jvm_thread_dump() {
  kill -QUIT "$test_jvm_pid" 2>/dev/null || true
  sleep 2
  echo "Quarkus test JVM log, with its thread dump:" >&2
  cat "$TEST_JVM_LOG" >&2
  kill -KILL "$test_jvm_pid" 2>/dev/null || true
  exit 143
}
await_test_jvm() {
  trap print_test_jvm_thread_dump TERM
  set +e
  wait "$test_jvm_pid"
  test_jvm_status=$?
  set -e
  trap - TERM
}

# Writes the session Quarkus test mode runs, and the jar the JVM starts from, into the runtime
# directory: the Quarkifier reads this action's application model and dev modules.
prepare_test_mode_session() {
  local artifact_paths
  artifact_paths=$(mktemp "$TEST_TMPDIR/artifact-paths.XXXXXX")
  CP_PREFIX="${WORKSPACE_DIR}/" awk \
    'BEGIN{FS="\t"; OFS=FS; p=ENVIRON["CP_PREFIX"]} NF==2 {$2=p $2; print}' \
    <"${WORKSPACE_DIR}/%{artifact_paths_file}" >"$artifact_paths"
  mkdir -p "$RUNTIME_DIR/tmp"
  log_launcher_phase "preparing the session and runtime jar"
  # The Quarkifier's file operations use StructuredTaskScope, a preview API in Java 27.
  "$JAVA" --enable-preview -XX:+UseCompactObjectHeaders -Djava.util.logging.manager=org.jboss.logmanager.LogManager \
    -jar "$TOOL_JAR" test-runtime \
    --runtime-dir "$RUNTIME_DIR" \
    --application-model "${WORKSPACE_DIR}/%{model_file}" \
    --test-classes %{test_selection} \
    --artifact-paths-file "$artifact_paths" \
    --action-runfiles "$RUNFILES_DIR" \
    --runtime-runfiles "$RUNTIME_RUNFILES_DIR" \
    --app-name "%{app_name}" \
    --build-properties-file "${WORKSPACE_DIR}/%{build_properties_file}" \
    --core-deployment-class-path-file "${WORKSPACE_DIR}/%{core_deployment_class_path}" \
    --request-output "$RUNTIME_DIR/session-request.properties" \
    --runtime-jar-output "$RUNTIME_DIR/test-mode-runtime.jar" \
    --test-mode-runtime-jar "$RUNTIME_WORKSPACE_DIR/%{test_mode_runtime_jar}" \
    --test-mode-runtime-main-class "$RUNTIME_MAIN"
}

case "$LAUNCH_MODE" in
  checkpoint)
    prepare_test_mode_session
    # Test mode starts without running a test, pauses continuous testing and checkpoints the idle
    # JVM, which then exits. The JVM's flags are the runtime's own, the declared build properties
    # and the test's (quarkus_test_impl.bzl's _TEST_RUNTIME_JVM_FLAGS), which the checkpoint keeps.
    # Generic CPU features let a test action on another executor's CPU restore it.
    launch_test_jvm %{runtime_jvm_flags} \
      -XX:CRaCEngine=warp \
      -XX:CRaCCheckpointTo="$CHECKPOINT_OUTPUT/jvm" \
      -XX:CPUFeatures=generic \
      -Djdk.crac.resource-policies="$RUNTIME_WORKSPACE_DIR/%{resource_policies}" \
      -Djdk.crac.collect-fd-stacktraces=true \
      -jar "$RUNTIME_DIR/test-mode-runtime.jar" checkpoint "$RUNTIME_DIR/session-request.properties"
    log_launcher_phase "test JVM pid=$test_jvm_pid starting test mode to checkpoint it"
    await_test_jvm
    cat "$TEST_JVM_LOG"
    if [ ! -d "$CHECKPOINT_OUTPUT/jvm" ] || [ -z "$(ls -A "$CHECKPOINT_OUTPUT/jvm")" ]; then
      echo "ERROR: the test JVM exited with $test_jvm_status without checkpointing" >&2
      exit 1
    fi
    tar -C "$TEST_JVM_ROOT" -cf "$CHECKPOINT_OUTPUT/runtime.tar" runtime
    log_launcher_phase "test JVM checkpointed: $(du -sh "$CHECKPOINT_OUTPUT/jvm" | cut -f1) image, $(du -sh "$CHECKPOINT_OUTPUT/runtime.tar" | cut -f1) runtime directory"
    exit 0
    ;;
  restore)
    tar -C "$TEST_JVM_ROOT" -xf "$CHECKPOINT_INPUT/runtime.tar"
    REPORTS_DIR=$(mktemp -d "$TEST_TMPDIR/junit-reports.XXXXXX")
    export QUARKUS_TEST_SELECTION=%{test_selection}
    export QUARKUS_TEST_REPORTS_DIR="$REPORTS_DIR"
    launch_test_jvm -XX:CRaCRestoreFrom="$CHECKPOINT_INPUT/jvm"
    log_launcher_phase "test JVM pid=$test_jvm_pid restoring idle test mode"
    ;;
  start)
    prepare_test_mode_session
    REPORTS_DIR=$(mktemp -d "$TEST_TMPDIR/junit-reports.XXXXXX")
    export QUARKUS_TEST_SELECTION=%{test_selection}
    export QUARKUS_TEST_REPORTS_DIR="$REPORTS_DIR"
    launch_test_jvm %{runtime_jvm_flags} \
      -jar "$RUNTIME_DIR/test-mode-runtime.jar" run "$RUNTIME_DIR/session-request.properties"
    log_launcher_phase "test JVM pid=$test_jvm_pid starting test mode"
    ;;
esac

await_test_jvm
cat "$TEST_JVM_LOG"
log_launcher_phase "test JVM exited with $test_jvm_status"
FINAL_EXIT=$test_jvm_status

source "${WORKSPACE_DIR}/%{reports_helper}"
_save_soci_snapshotter_log
if [ -n "${XML_OUTPUT_FILE:-}" ] && ! _write_bazel_test_xml "$XML_OUTPUT_FILE" "$REPORTS_DIR"; then
  echo "ERROR: Failed to write Bazel JUnit XML report" >&2
  if [ "$FINAL_EXIT" -eq 0 ]; then FINAL_EXIT=1; fi
fi
rm -rf "$REPORTS_DIR"
exit "$FINAL_EXIT"
