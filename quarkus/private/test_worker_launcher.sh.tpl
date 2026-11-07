#!/usr/bin/env bash
set -euo pipefail

RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"
RUNFILES_DIR=$(cd "$RUNFILES_DIR" && pwd)
WORKSPACE_DIR="${RUNFILES_DIR}/%{workspace}"
%{runfiles_env}
JAVA="${WORKSPACE_DIR}/%{java_home}/bin/java"
TOOL_JAR="${WORKSPACE_DIR}/%{tool_jar}"
BSDTAR="${WORKSPACE_DIR}/%{bsdtar}"
TEST_JVM_MAIN=com.clementguillot.quarkifier.testing.runtime.TestJvmEntryPoint

# The test JVM reads everything at fixed paths, the same in the test checkpoint action and in each
# test action restoring its checkpoint: the JDK's checkpoint engine reopens the files the JVM held
# at the paths it opened them by. Everything lives in RAM, on a ramfs.
TEST_JVM_ROOT=/tmp/rules-quarkus
# The action's runfiles, bind-mounted.
RUNTIME_RUNFILES_DIR="$TEST_JVM_ROOT/runfiles"
RUNTIME_WORKSPACE_DIR="$RUNTIME_RUNFILES_DIR/%{workspace}"
RUNTIME_JAVA="$RUNTIME_WORKSPACE_DIR/%{java_home}/bin/java"
# The JVM's application model, its class path and its working directory, the project Quarkus
# writes below; the JVM's temporary files, which Quarkus writes while it augments, are here too, so
# the checkpoint holds them.
RUNTIME_DIR="$TEST_JVM_ROOT/runtime"
RUNTIME_TMPDIR="$RUNTIME_DIR/tmp"
# The JDK's checkpoint image.
CHECKPOINT_IMAGE_DIR="$TEST_JVM_ROOT/checkpoint"
TEST_JVM_TMPDIR="$TEST_JVM_ROOT/tmp"
TEST_JVM_OUTPUTS_DIR="$TEST_JVM_ROOT/outputs"
TEST_JVM_LOG="$TEST_JVM_ROOT/test-jvm.log"
# The JVM's JUnit XML reports. The checkpointed JVM's report listener holds this path, and writes
# the restoring action's reports there.
REPORTS_DIR="$TEST_JVM_ROOT/reports"

# The checkpoint action names its output file; a test with a checkpoint restores it from its
# inputs; any other test starts its JVM.
CHECKPOINT="%{checkpoint}"
if [ -n "${QUARKUS_TEST_CHECKPOINT_FILE:-}" ]; then
  LAUNCH_MODE=checkpoint
  CHECKPOINT_OUTPUT=$(realpath -m "$QUARKUS_TEST_CHECKPOINT_FILE")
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
# A recycled VM still holds the previous action's runfiles mount.
if mountpoint -q "$RUNTIME_RUNFILES_DIR"; then
  umount --lazy "$RUNTIME_RUNFILES_DIR"
fi
rm -rf "$RUNTIME_DIR" "$CHECKPOINT_IMAGE_DIR" "$TEST_JVM_TMPDIR" "$TEST_JVM_OUTPUTS_DIR" "$TEST_JVM_LOG" "$REPORTS_DIR"
mkdir -p "$RUNTIME_RUNFILES_DIR" "$TEST_JVM_TMPDIR" "$TEST_JVM_OUTPUTS_DIR" "$REPORTS_DIR"
mount --bind "$RUNFILES_DIR" "$RUNTIME_RUNFILES_DIR"
log_launcher_phase "$LAUNCH_MODE; $(nproc) processors; runfiles $RUNFILES_DIR mounted at $RUNTIME_RUNFILES_DIR"
release_runfiles_mount() {
  local status=$?
  umount "$RUNTIME_RUNFILES_DIR"
  exit "$status"
}
trap release_runfiles_mount EXIT

# The test JVM, in the background so the TERM trap runs while it is waited for, its output in its
# log. Its environment is the action's, with the runfiles where the JVM reads them, and Bazel's test
# environment: the checkpoint action is a build action, which Bazel gives none, and the JVM
# augments the suite's applications there, reading their configuration.
launch_test_jvm() {
  (
    cd "$RUNTIME_DIR/project"
    export RUNFILES_DIR="$RUNTIME_RUNFILES_DIR"
    export JAVA_RUNFILES="$RUNFILES_DIR"
    export TEST_SRCDIR="$RUNFILES_DIR"
    export TEST_WORKSPACE="%{workspace}"
    export TEST_TMPDIR="$TEST_JVM_TMPDIR"
    export TEST_UNDECLARED_OUTPUTS_DIR="$TEST_JVM_OUTPUTS_DIR"
    unset RUNFILES_MANIFEST_FILE TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR XML_OUTPUT_FILE
    exec "$RUNTIME_JAVA" "$@"
  ) </dev/null >>"$TEST_JVM_LOG" 2>&1 &
  test_jvm_pid=$!
  # The log reaches the action's output as the JVM writes it, so an action killed at its timeout,
  # which a Firecracker executor does without a signal, keeps everything the JVM logged until then.
  # tail reads the log to its end once the JVM has exited, and then exits.
  tail --pid="$test_jvm_pid" -n +1 -F "$TEST_JVM_LOG" 2>/dev/null &
  test_jvm_log_stream_pid=$!
}
# An action sent SIGTERM at its timeout has the JVM print its threads into its log before it is
# killed.
print_test_jvm_thread_dump() {
  kill -QUIT "$test_jvm_pid" 2>/dev/null || true
  sleep 2
  kill -KILL "$test_jvm_pid" 2>/dev/null || true
  wait "$test_jvm_log_stream_pid" 2>/dev/null || true
  exit 143
}
await_test_jvm() {
  trap print_test_jvm_thread_dump TERM
  set +e
  wait "$test_jvm_pid"
  test_jvm_status=$?
  wait "$test_jvm_log_stream_pid"
  set -e
  trap - TERM
}

# Writes the test JVM's application model, its class path argument file and its project into the
# runtime directory: the Quarkifier reads this action's application model and class path.
prepare_test_jvm() {
  local artifact_paths
  artifact_paths=$(mktemp "$TEST_TMPDIR/artifact-paths.XXXXXX")
  CP_PREFIX="${WORKSPACE_DIR}/" awk \
    'BEGIN{FS="\t"; OFS=FS; p=ENVIRON["CP_PREFIX"]} NF==2 {$2=p $2; print}' \
    <"${WORKSPACE_DIR}/%{artifact_paths_file}" >"$artifact_paths"
  mkdir -p "$RUNTIME_TMPDIR"
  log_launcher_phase "preparing the test JVM's application model and class path"
  # The Quarkifier's file operations use StructuredTaskScope, a preview API in Java 27.
  "$JAVA" --enable-preview -XX:+UseCompactObjectHeaders -Djava.util.logging.manager=org.jboss.logmanager.LogManager \
    -jar "$TOOL_JAR" test-runtime \
    --runtime-dir "$RUNTIME_DIR" \
    --application-model "${WORKSPACE_DIR}/%{model_file}" \
    --artifact-paths-file "$artifact_paths" \
    --action-runfiles "$RUNFILES_DIR" \
    --runtime-runfiles "$RUNTIME_RUNFILES_DIR" \
    --runtime-workspace "$RUNTIME_WORKSPACE_DIR" \
    --class-path-file "${WORKSPACE_DIR}/%{class_path_file}" \
    --test-classes-dir "$RUNTIME_WORKSPACE_DIR/%{test_classes_directory}" \
    --test-jvm-entry-point-jar "$RUNTIME_WORKSPACE_DIR/%{test_jvm_entry_point_jar}" \
    --java-arguments-output "$RUNTIME_DIR/test-jvm-arguments"
}

export QUARKUS_TEST_REPORTS_DIR="$REPORTS_DIR"
export QUARKUS_TEST_FAIL_FAST=%{fail_fast}
export QUARKUS_TEST_FAIL_IF_NO_TESTS=%{fail_if_no_tests}
case "$LAUNCH_MODE" in
  checkpoint)
    prepare_test_jvm
    # The JVM runs the suite's warm-up class, which starts its application, and checkpoints before
    # the next class, then exits (TestJvmEntryPoint). The JVM's flags are its own, the declared build properties and
    # the test's (quarkus_test_impl.bzl's _TEST_JVM_FLAGS), which the checkpoint keeps. Generic CPU
    # features let a test action on another executor's CPU restore it.
    launch_test_jvm %{test_jvm_flags} \
      -Djava.io.tmpdir="$RUNTIME_TMPDIR" \
      -XX:CRaCEngine=warp \
      -XX:CRaCCheckpointTo="$CHECKPOINT_IMAGE_DIR" \
      -XX:CPUFeatures=generic \
      -Djdk.crac.resource-policies="$RUNTIME_WORKSPACE_DIR/%{resource_policies}" \
      -Djdk.crac.collect-fd-stacktraces=true \
      -Djunit.quarkus.orderer.secondary-orderer=com.clementguillot.quarkifier.testing.runtime.WarmUpClassOrderer \
      "@$RUNTIME_DIR/test-jvm-arguments" "$TEST_JVM_MAIN" checkpoint "$QUARKUS_TEST_WARM_UP_CLASS" %{test_selection}
    log_launcher_phase "test JVM pid=$test_jvm_pid running the warm-up class $QUARKUS_TEST_WARM_UP_CLASS to checkpoint after it"
    # Bazel gives a build action no timeout: past the checkpoint's own, the launcher is sent TERM,
    # as a test action past its timeout is, and prints the JVM's threads and log.
    # The deadline takes its sleep down with it when the launcher ends it, and holds none of the
    # action's output open: the executor waits for that output to close.
    (
      trap 'kill "$checkpoint_deadline_sleep_pid" 2>/dev/null; exit 0' TERM
      sleep "$QUARKUS_TEST_CHECKPOINT_TIMEOUT_SECONDS" &
      checkpoint_deadline_sleep_pid=$!
      wait "$checkpoint_deadline_sleep_pid" && kill -TERM $$
    ) </dev/null >/dev/null 2>&1 &
    checkpoint_deadline_pid=$!
    await_test_jvm
    kill "$checkpoint_deadline_pid" 2>/dev/null || true
    if [ ! -d "$CHECKPOINT_IMAGE_DIR" ] || [ -z "$(ls -A "$CHECKPOINT_IMAGE_DIR")" ]; then
      echo "ERROR: the test JVM exited with $test_jvm_status without checkpointing" >&2
      exit 1
    fi
    # The checkpoint is one file, the action's output: the image and the runtime directory, zstd
    # level 3 on a compression thread per online CPU (libarchive's zstd:threads=0), segmented into
    # independent zstd frames of 8 MB of the tar each (zstd:max-frame-in).
    "$BSDTAR" --zstd --options zstd:compression-level=3,zstd:threads=0,zstd:max-frame-in=8M \
      -cf "$CHECKPOINT_OUTPUT" -C "$TEST_JVM_ROOT" checkpoint runtime
    log_launcher_phase "test JVM checkpointed: $(du -sh "$CHECKPOINT_IMAGE_DIR" | cut -f1) image, $(du -sh "$RUNTIME_DIR" | cut -f1) runtime directory, $(du -sh "$CHECKPOINT_OUTPUT" | cut -f1) compressed"
    exit 0
    ;;
  restore)
    log_launcher_phase "reading the checkpoint"
    "$BSDTAR" --zstd -xf "$CHECKPOINT_INPUT" -C "$TEST_JVM_ROOT"
    export QUARKUS_TEST_SELECTION=%{test_selection}
    launch_test_jvm -XX:CRaCRestoreFrom="$CHECKPOINT_IMAGE_DIR"
    log_launcher_phase "test JVM pid=$test_jvm_pid restoring the suite's started application"
    ;;
  start)
    prepare_test_jvm
    launch_test_jvm %{test_jvm_flags} \
      -Djava.io.tmpdir="$RUNTIME_TMPDIR" \
      "@$RUNTIME_DIR/test-jvm-arguments" "$TEST_JVM_MAIN" run %{test_selection}
    log_launcher_phase "test JVM pid=$test_jvm_pid starting"
    ;;
esac

await_test_jvm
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
