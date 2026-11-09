#!/usr/bin/env bash
set -euo pipefail

RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"
RUNFILES_DIR=$(cd "$RUNFILES_DIR" && pwd)
export RUNFILES_DIR
WORKSPACE_DIR="${RUNFILES_DIR}/%{workspace}"
JAVA="${WORKSPACE_DIR}/%{java_home}/bin/java"
TOOL_JAR="${WORKSPACE_DIR}/%{tool_jar}"
TEST_JVM_MAIN=com.clementguillot.quarkifier.testing.runtime.TestJvmEntryPoint

# The test JVM reads everything at fixed paths, the same in the test checkpoint action and in each
# test action restoring its checkpoint: the JDK's checkpoint engine reopens the files the JVM held
# at the paths it opened them by.
TEST_JVM_ROOT=/tmp/rules-quarkus
# The action's runfiles, bind-mounted.
RUNTIME_RUNFILES_DIR="$TEST_JVM_ROOT/runfiles"
RUNTIME_WORKSPACE_DIR="$RUNTIME_RUNFILES_DIR/%{workspace}"
AUGMENTATION_INPUTS_DIR="$TEST_JVM_ROOT/augmentation-inputs"
# The test's environment, its runfiles paths under that mount: the same values in the checkpointed
# JVM and the JVM restored from it, which reads its runfiles through the mount.
%{runfiles_env}
RUNTIME_JAVA="$RUNTIME_WORKSPACE_DIR/%{java_home}/bin/java"
# The JVM's application model, its class path and its working directory, the project Quarkus
# writes below; the JVM's temporary files, which Quarkus writes while it augments, are here too, so
# the checkpoint holds them.
RUNTIME_DIR="$TEST_JVM_ROOT/runtime"
RUNTIME_TMPDIR="$RUNTIME_DIR/tmp"
TEST_JVM_TMPDIR="$TEST_JVM_ROOT/tmp"
TEST_JVM_OUTPUTS_DIR="$TEST_JVM_ROOT/outputs"
TEST_JVM_LOG="$TEST_JVM_ROOT/test-jvm.log"
# The JVM's JUnit XML reports. The checkpointed JVM's report listener holds this path, and writes
# the restoring action's reports there.
REPORTS_DIR="$TEST_JVM_ROOT/reports"
CHECKPOINT_MOUNT_DIR="$TEST_JVM_ROOT/checkpoint-image"
CHECKPOINT_MKSQUASHFS="$WORKSPACE_DIR/%{checkpoint_mksquashfs}"
source "$WORKSPACE_DIR/%{checkpoint_image_helper}"

# The declared output holds the LZ4-compressed SquashFS Warp image, the runtime directory and
# services' data. Warp writes on scratch and restores directly from the mounted compressed input.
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
if [ "$LAUNCH_MODE" = checkpoint ]; then
  if [ ! -f "$CHECKPOINT_MKSQUASHFS" ] || [ ! -x "$CHECKPOINT_MKSQUASHFS" ]; then
    echo "ERROR: checkpoint_mksquashfs must name an executable tool" >&2
    exit 1
  fi
fi
if [ -z "${TEST_TMPDIR:-}" ]; then
  echo "ERROR: TEST_TMPDIR is not set; Quarkus tests run through 'bazel test'" >&2
  exit 1
fi

# UTC with milliseconds, as the Quarkus log and the snapshotter's log time their own lines.
log_launcher_phase() {
  echo "$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ) Quarkus test launcher: $*"
}

mkdir -p "$TEST_JVM_ROOT" "$TEST_TMPDIR"

# The container services the test runs beside (quarkus_dev_services): the Docker runtime, the
# images' variables and the Compose project. An augmenting JVM discovers already-running services.
# A restoring JVM starts beside Compose and waits in its first application CRaC restore callback.
# Its application expects the data its startup wrote in the checkpoint action: the
# checkpointed services start from the checkpoint's copy of their data.
DEV_SERVICES_SCRIPT="%{dev_services_script}"
if [ -n "$DEV_SERVICES_SCRIPT" ]; then
  source "$RUNFILES_DIR/$DEV_SERVICES_SCRIPT"
  case "$LAUNCH_MODE" in
    checkpoint) start_dev_services checkpoint "$CHECKPOINT_OUTPUT/services" ;;
    restore) export_dev_service_variables ;;
    *) start_dev_services ;;
  esac
fi
# A recycled VM still holds the previous action's runfiles mount, and a restoring action's runtime
# directory mount.
for previous_mount in "$RUNTIME_RUNFILES_DIR" "$RUNTIME_DIR" "$AUGMENTATION_INPUTS_DIR"; do
  if mountpoint -q "$previous_mount"; then
    umount --lazy "$previous_mount"
  fi
done
rm -rf "$RUNTIME_DIR" "$TEST_JVM_TMPDIR" "$TEST_JVM_OUTPUTS_DIR" "$TEST_JVM_LOG" "$REPORTS_DIR"
mkdir -p "$RUNTIME_RUNFILES_DIR" "$TEST_JVM_TMPDIR" "$TEST_JVM_OUTPUTS_DIR" "$REPORTS_DIR"
mount --bind "$RUNFILES_DIR" "$RUNTIME_RUNFILES_DIR"
log_launcher_phase "$LAUNCH_MODE; $(nproc) processors; runfiles $RUNFILES_DIR mounted at $RUNTIME_RUNFILES_DIR"
release_test_jvm_resources() {
  local status=$?
  if [ -n "${dev_services_pid:-}" ]; then
    kill "$dev_services_pid" 2>/dev/null || true
    wait "$dev_services_pid" 2>/dev/null || true
  fi
  if [ -n "${test_jvm_pid:-}" ] && kill -0 "$test_jvm_pid" 2>/dev/null; then
    log_launcher_phase "stopping test JVM pid=$test_jvm_pid"
    kill -TERM "$test_jvm_pid" 2>/dev/null || true
    wait "$test_jvm_pid" 2>/dev/null || true
  fi
  if [ -n "${checkpoint_capture_dir:-}" ]; then
    rm -rf "$checkpoint_capture_dir"
  fi
  if ! unmount_checkpoint_image; then
    status=1
  fi
  if mountpoint -q "$AUGMENTATION_INPUTS_DIR"; then
    if ! umount "$AUGMENTATION_INPUTS_DIR"; then
      status=1
    else
      log_launcher_phase "augmentation inputs unmounted"
    fi
  fi
  if [ -n "${dev_services_ready_fd:-}" ]; then
    exec {dev_services_ready_fd}>&-
    rm -f "$QUARKUS_TEST_DEV_SERVICES_READY_PIPE"
  fi
  if [ -n "$DEV_SERVICES_SCRIPT" ]; then
    if ! stop_dev_services && [ "$status" -eq 0 ]; then
      status=1
    fi
    if ! release_dev_services_container_runtime && [ "$status" -eq 0 ]; then
      status=1
    fi
  fi
  if mountpoint -q "$RUNTIME_DIR"; then
    umount "$RUNTIME_DIR"
  fi
  umount "$RUNTIME_RUNFILES_DIR"
  exit "$status"
}
trap release_test_jvm_resources EXIT

AUGMENTATION_RUNFILES_DIR="$RUNTIME_RUNFILES_DIR"
AUGMENTATION_WORKSPACE_DIR="$RUNTIME_WORKSPACE_DIR"
if [ -n "%{augmentation_inputs}" ]; then
  augmentation_image=$(realpath -e "$WORKSPACE_DIR/%{augmentation_inputs}")
  mkdir -p "$AUGMENTATION_INPUTS_DIR"
  mount -t squashfs -o loop,ro "$augmentation_image" "$AUGMENTATION_INPUTS_DIR"
  AUGMENTATION_RUNFILES_DIR="$AUGMENTATION_INPUTS_DIR"
  AUGMENTATION_WORKSPACE_DIR="$AUGMENTATION_INPUTS_DIR/%{workspace}"
  TOOL_JAR="$AUGMENTATION_WORKSPACE_DIR/%{tool_jar}"
  log_launcher_phase "augmentation inputs mounted directly: $augmentation_image -> $AUGMENTATION_INPUTS_DIR (SquashFS/LZ4)"
fi

# The JVM's runtime directory: the checkpoint's runtime/, mounted. The checkpointed JVM writes it in
# the checkpoint action's output; the restored JVM finds there, in its action's inputs, the files it
# has open or mapped, and goes on writing to them: a Firecracker action's inputs are a disk image
# the executor builds for the action, so nothing written there reaches the cache.
case "$LAUNCH_MODE" in
  checkpoint) checkpoint_runtime_dir="$CHECKPOINT_OUTPUT/runtime" ;;
  restore) checkpoint_runtime_dir="$CHECKPOINT_INPUT/runtime" ;;
  *) checkpoint_runtime_dir="" ;;
esac
mkdir -p "$RUNTIME_DIR"
if [ -n "$checkpoint_runtime_dir" ]; then
  mkdir -p "$checkpoint_runtime_dir"
  mount --bind "$checkpoint_runtime_dir" "$RUNTIME_DIR"
fi

# The test JVM, in the background so the TERM trap runs while it is waited for, its output in its
# log. Its environment is the action's, with the runfiles where the JVM reads them, and Bazel's test
# environment: the checkpoint action is a build action, which Bazel gives none, and the JVM
# augments the suite's applications there, reading their configuration.
launch_test_jvm() {
  (
    if [ -n "${dev_services_ready_fd:-}" ]; then
      exec {dev_services_ready_fd}>&-
    fi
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
# Sends the launcher TERM once the given number of seconds has passed, so it prints the JVM's threads
# and log: a Firecracker executor kills an action past its timeout without a signal, and Bazel gives
# a build action no timeout at all. The deadline takes its sleep down with it when the launcher ends
# it, and holds none of the action's output open: the executor waits for that output to close.
start_test_jvm_deadline() {
  local seconds="$1"
  (
    trap 'kill "$test_jvm_deadline_sleep_pid" 2>/dev/null; exit 0' TERM
    sleep "$seconds" &
    test_jvm_deadline_sleep_pid=$!
    wait "$test_jvm_deadline_sleep_pid" && kill -TERM $$
  ) </dev/null >/dev/null 2>&1 &
  test_jvm_deadline_pid=$!
}
stop_test_jvm_deadline() {
  kill "$test_jvm_deadline_pid" 2>/dev/null || true
}
await_test_jvm() {
  trap print_test_jvm_thread_dump TERM
  set +e
  wait "$test_jvm_pid"
  test_jvm_status=$?
  if [ -n "${dev_services_pid:-}" ]; then
    # A JVM that exits before readiness must not leave Compose or its signal writer running.
    kill "$dev_services_pid" 2>/dev/null || true
    wait "$dev_services_pid"
    dev_services_status=$?
    dev_services_pid=""
    if [ "$dev_services_status" -ne 0 ] && [ "$test_jvm_status" -eq 0 ]; then
      test_jvm_status=1
    fi
  fi
  wait "$test_jvm_log_stream_pid"
  set -e
  trap - TERM
}

# Writes the test JVM's application model, its class path argument file and its project into the
# runtime directory: the Quarkifier reads this action's application model and class path.
prepare_test_jvm() {
  local artifact_paths
  artifact_paths=$(mktemp "$TEST_TMPDIR/artifact-paths.XXXXXX")
  CP_PREFIX="${AUGMENTATION_WORKSPACE_DIR}/" awk \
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
    --action-runfiles "$AUGMENTATION_RUNFILES_DIR" \
    --runtime-runfiles "$AUGMENTATION_RUNFILES_DIR" \
    --runtime-workspace "$AUGMENTATION_WORKSPACE_DIR" \
    --class-path-file "${WORKSPACE_DIR}/%{class_path_file}" \
    --test-classes-dir "$AUGMENTATION_WORKSPACE_DIR/%{test_classes_directory}" \
    --test-jvm-entry-point-jar "$AUGMENTATION_WORKSPACE_DIR/%{test_jvm_entry_point_jar}" \
    --java-arguments-output "$RUNTIME_DIR/test-jvm-arguments"
}

export QUARKUS_TEST_REPORTS_DIR="$REPORTS_DIR"
export QUARKUS_TEST_FAIL_FAST=%{fail_fast}
export QUARKUS_TEST_FAIL_IF_NO_TESTS=%{fail_if_no_tests}
case "$LAUNCH_MODE" in
  checkpoint)
    checkpoint_capture_dir=$(mktemp -d "$TEST_JVM_ROOT/checkpoint-capture.XXXXXX")
    CHECKPOINT_IMAGE_DIR="$checkpoint_capture_dir/image"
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
    # Past the checkpoint's own timeout, the launcher prints the JVM's threads and log.
    start_test_jvm_deadline "$QUARKUS_TEST_CHECKPOINT_TIMEOUT_SECONDS"
    await_test_jvm
    stop_test_jvm_deadline
    if [ ! -s "$CHECKPOINT_IMAGE_DIR/core.img" ]; then
      echo "ERROR: the test JVM exited with $test_jvm_status without checkpointing" >&2
      exit 1
    fi
    # The data the application's startup wrote into the checkpointed services, such as its
    # migrated databases, which the restored application expects, written out into the output.
    if [ -n "$DEV_SERVICES_SCRIPT" ]; then
      stop_checkpointed_services "$CHECKPOINT_OUTPUT/services"
    fi
    log_launcher_phase "test JVM checkpointed: $(du -sh "$CHECKPOINT_IMAGE_DIR/core.img" | cut -f1) core.img, $(du -sh "$CHECKPOINT_OUTPUT/runtime" | cut -f1) runtime directory"
    compress_checkpoint_image "$CHECKPOINT_IMAGE_DIR" "$CHECKPOINT_OUTPUT"
    rm -rf "$checkpoint_capture_dir"
    exit 0
    ;;
  restore)
    export QUARKUS_TEST_SELECTION=%{test_selection}
    if [ -n "$DEV_SERVICES_SCRIPT" ]; then
      export QUARKUS_TEST_DEV_SERVICES_READY_PIPE="$TEST_JVM_TMPDIR/dev-services-ready"
      mkfifo "$QUARKUS_TEST_DEV_SERVICES_READY_PIPE"
      # Keep the pipe open until JVM exit: readiness can arrive before its restore hook reads.
      # The JVM does not inherit this descriptor; its hook opens the pipe after restore.
      exec {dev_services_ready_fd}<>"$QUARKUS_TEST_DEV_SERVICES_READY_PIPE"
      (
        # Startup overlaps checkpoint mounting and JVM restore. Terminate the launcher
        # on failure: its exit trap stops a JVM if launched and cleans up the containers.
        trap 'status=$?; if [ "$status" -ne 0 ]; then log_launcher_phase "Dev Services startup failed with $status"; kill -TERM $$ 2>/dev/null || true; fi' EXIT
        start_dev_services restore "$CHECKPOINT_INPUT/services"
        log_launcher_phase "Dev Services ready; signalling the application restore hook"
        printf 1 >&"$dev_services_ready_fd"
        log_launcher_phase "Dev Services readiness signal written"
      ) &
      dev_services_pid=$!
    fi
    log_launcher_phase "preparing checkpoint image while Dev Services start"
    mount_checkpoint_image "$CHECKPOINT_INPUT" "$CHECKPOINT_MOUNT_DIR"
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

# Shortly before Bazel's test timeout (TEST_TIMEOUT, in seconds from the action's start, which the
# launcher's start approximates: bash's SECONDS counts from it), the launcher prints the JVM's
# threads and log, leaving it the time to.
TEST_JVM_THREAD_DUMP_SECONDS_BEFORE_TIMEOUT=15
if [ -n "${TEST_TIMEOUT:-}" ]; then
  test_jvm_thread_dump_delay=$((TEST_TIMEOUT - TEST_JVM_THREAD_DUMP_SECONDS_BEFORE_TIMEOUT - SECONDS))
  if [ "$test_jvm_thread_dump_delay" -gt 0 ]; then
    start_test_jvm_deadline "$test_jvm_thread_dump_delay"
  fi
fi
await_test_jvm
if [ -n "${test_jvm_deadline_pid:-}" ]; then
  stop_test_jvm_deadline
fi
log_launcher_phase "test JVM exited with $test_jvm_status"
FINAL_EXIT=$test_jvm_status

source "${WORKSPACE_DIR}/%{reports_helper}"
if [ -n "${XML_OUTPUT_FILE:-}" ] && ! _write_bazel_test_xml "$XML_OUTPUT_FILE" "$REPORTS_DIR"; then
  echo "ERROR: Failed to write Bazel JUnit XML report" >&2
  if [ "$FINAL_EXIT" -eq 0 ]; then FINAL_EXIT=1; fi
fi
rm -rf "$REPORTS_DIR"
exit "$FINAL_EXIT"
