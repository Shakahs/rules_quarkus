#!/usr/bin/env bash
set -euo pipefail

RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"
RUNFILES_DIR=$(cd "$RUNFILES_DIR" && pwd)
export RUNFILES_DIR
WORKSPACE_DIR="${RUNFILES_DIR}/%{workspace}"
JAVA="${WORKSPACE_DIR}/%{java_home}/bin/java"
TOOL_JAR="${WORKSPACE_DIR}/%{tool_jar}"
TEST_JVM_MAIN=com.clementguillot.quarkifier.testing.runtime.TestJvmEntryPoint

if [ -z "${TEST_TMPDIR:-}" ]; then
  echo "ERROR: TEST_TMPDIR is not set; Quarkus tests run through 'bazel test'" >&2
  exit 1
fi

# The test's environment, its runfiles paths made absolute: the test JVM runs from a project
# directory of its own.
%{runfiles_env}

# Everything the test JVM writes: its application model, class path and working directory, the
# project Quarkus writes below (RUNTIME_DIR), its temporary files, outputs and log, and its JUnit
# XML reports.
TEST_JVM_ROOT="$TEST_TMPDIR/quarkus-test-jvm"
RUNTIME_DIR="$TEST_JVM_ROOT/runtime"
RUNTIME_TMPDIR="$RUNTIME_DIR/tmp"
TEST_JVM_TMPDIR="$TEST_JVM_ROOT/tmp"
TEST_JVM_OUTPUTS_DIR="$TEST_JVM_ROOT/outputs"
TEST_JVM_LOG="$TEST_JVM_ROOT/test-jvm.log"
REPORTS_DIR="$TEST_JVM_ROOT/reports"

# UTC with milliseconds, as the Quarkus log times its own lines.
log_launcher_phase() {
  echo "$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ) Quarkus test launcher: $*"
}

rm -rf "$TEST_JVM_ROOT"
mkdir -p "$RUNTIME_TMPDIR" "$TEST_JVM_TMPDIR" "$TEST_JVM_OUTPUTS_DIR" "$REPORTS_DIR"

# The container services the test runs beside (quarkus_dev_services): the Docker runtime, the
# images' variables and the Compose project. The augmenting JVM discovers the running services.
DEV_SERVICES_SCRIPT="%{dev_services_script}"
if [ -n "$DEV_SERVICES_SCRIPT" ]; then
  source "$RUNFILES_DIR/$DEV_SERVICES_SCRIPT"
  start_dev_services
fi
log_launcher_phase "$(nproc) processors"
release_test_jvm_resources() {
  local status=$?
  if [ -n "${test_jvm_pid:-}" ] && kill -0 "$test_jvm_pid" 2>/dev/null; then
    log_launcher_phase "stopping test JVM pid=$test_jvm_pid"
    kill -TERM "$test_jvm_pid" 2>/dev/null || true
    wait "$test_jvm_pid" 2>/dev/null || true
  fi
  if [ -n "$DEV_SERVICES_SCRIPT" ]; then
    if ! stop_dev_services && [ "$status" -eq 0 ]; then
      status=1
    fi
    if ! release_dev_services_container_runtime && [ "$status" -eq 0 ]; then
      status=1
    fi
  fi
  exit "$status"
}
trap release_test_jvm_resources EXIT

# The test JVM, in the background so the TERM trap runs while it is waited for, its output in its
# log.
launch_test_jvm() {
  (
    cd "$RUNTIME_DIR/project"
    export JAVA_RUNFILES="$RUNFILES_DIR"
    export TEST_SRCDIR="$RUNFILES_DIR"
    export TEST_WORKSPACE="%{workspace}"
    export TEST_TMPDIR="$TEST_JVM_TMPDIR"
    export TEST_UNDECLARED_OUTPUTS_DIR="$TEST_JVM_OUTPUTS_DIR"
    unset RUNFILES_MANIFEST_FILE TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR XML_OUTPUT_FILE
    exec "$JAVA" "$@"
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
# and log: a Firecracker executor kills an action past its timeout without a signal. The deadline
# takes its sleep down with it when the launcher ends it, and holds none of the action's output
# open: the executor waits for that output to close.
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

# Writes the test JVM's application model, its class path argument file and its project into the
# runtime directory: the Quarkifier reads this action's application model and class path.
artifact_paths=$(mktemp "$TEST_TMPDIR/artifact-paths.XXXXXX")
CP_PREFIX="${WORKSPACE_DIR}/" awk \
  'BEGIN{FS="\t"; OFS=FS; p=ENVIRON["CP_PREFIX"]} NF==2 {$2=p $2; print}' \
  <"${WORKSPACE_DIR}/%{artifact_paths_file}" >"$artifact_paths"
log_launcher_phase "preparing the test JVM's application model and class path"
# The Quarkifier's file operations use StructuredTaskScope, a preview API in Java 25.
"$JAVA" --enable-preview -XX:+UseCompactObjectHeaders -Djava.util.logging.manager=org.jboss.logmanager.LogManager \
  -jar "$TOOL_JAR" test-runtime \
  --runtime-dir "$RUNTIME_DIR" \
  --application-model "${WORKSPACE_DIR}/%{model_file}" \
  --artifact-paths-file "$artifact_paths" \
  --action-runfiles "$RUNFILES_DIR" \
  --runtime-runfiles "$RUNFILES_DIR" \
  --runtime-workspace "$WORKSPACE_DIR" \
  --class-path-file "${WORKSPACE_DIR}/%{class_path_file}" \
  --test-classes-dir "$WORKSPACE_DIR/%{test_classes_directory}" \
  --test-jvm-entry-point-jar "$WORKSPACE_DIR/%{test_jvm_entry_point_jar}" \
  --java-arguments-output "$RUNTIME_DIR/test-jvm-arguments"

export QUARKUS_TEST_REPORTS_DIR="$REPORTS_DIR"
export QUARKUS_TEST_FAIL_FAST=%{fail_fast}
export QUARKUS_TEST_FAIL_IF_NO_TESTS=%{fail_if_no_tests}
# The JVM's flags are its own, the declared build properties and the test's (quarkus_test_impl.bzl's
# _TEST_JVM_FLAGS).
launch_test_jvm %{test_jvm_flags} \
  -Djava.io.tmpdir="$RUNTIME_TMPDIR" \
  "@$RUNTIME_DIR/test-jvm-arguments" "$TEST_JVM_MAIN" %{test_selection}
log_launcher_phase "test JVM pid=$test_jvm_pid starting"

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
trap print_test_jvm_thread_dump TERM
set +e
wait "$test_jvm_pid"
test_jvm_status=$?
wait "$test_jvm_log_stream_pid"
set -e
trap - TERM
if [ -n "${test_jvm_deadline_pid:-}" ]; then
  kill "$test_jvm_deadline_pid" 2>/dev/null || true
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
