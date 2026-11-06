#!/usr/bin/env bash
set -euo pipefail

RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"
WORKSPACE_DIR="${RUNFILES_DIR}/%{workspace}"
%{runfiles_env}
JAVA="${WORKSPACE_DIR}/%{java_home}/bin/java"
WORKER_JAR="${WORKSPACE_DIR}/%{worker_jar}"
WORKER_MAIN=com.clementguillot.quarkifier.testing.runtime.GuestTestWorker
IDENTITY=$(cat "${WORKSPACE_DIR}/%{identity}")
# This key is a declared Bazel output, including the JDK, model, dependencies and flags.
# A missing VM snapshot simply leaves no socket, and follows the same cold-start path.
RUNTIME_DIR="/tmp/rules-quarkus/${IDENTITY}"
ENDPOINT="${RUNTIME_DIR}/worker.sock"

if ! "$JAVA" -cp "$WORKER_JAR" "$WORKER_MAIN" probe "$ENDPOINT"; then
  # A guest executes one test action at a time. Close incompatible applications
  # through their existing worker endpoint before starting the replacement.
  for previous_endpoint in /tmp/rules-quarkus/*/worker.sock; do
    if [ -S "$previous_endpoint" ] && "$JAVA" -cp "$WORKER_JAR" "$WORKER_MAIN" probe "$previous_endpoint"; then
      "$JAVA" -cp "$WORKER_JAR" "$WORKER_MAIN" stop "$previous_endpoint"
      rm -rf "$(dirname "$previous_endpoint")"
    fi
  done
  rm -rf "$RUNTIME_DIR"
  mkdir -p "$RUNTIME_DIR/tmp"
  rm -f "$ENDPOINT"
  # Firecracker unmounts /workspace between actions, even when preserving its
  # contents. Stage only this rule's declared runtime, dereferencing runfiles
  # links so the resident JDK and classloaders never pin the workspace mount.
  RETAINED_RUNFILES_DIR="$RUNTIME_DIR/runfiles"
  RETAINED_WORKSPACE_DIR="$RETAINED_RUNFILES_DIR/%{workspace}"
  mkdir -p "$RETAINED_WORKSPACE_DIR"
  while IFS= read -r runtime_path; do
    [ -n "$runtime_path" ] || continue
    retained_path="$RETAINED_WORKSPACE_DIR/$runtime_path"
    mkdir -p "$(dirname "$retained_path")"
    cp -aL -- "$WORKSPACE_DIR/$runtime_path" "$retained_path"
  done < "$WORKSPACE_DIR/%{runtime_runfiles}"
  if [ -f "$RUNFILES_DIR/_repo_mapping" ]; then
    cp -L -- "$RUNFILES_DIR/_repo_mapping" "$RETAINED_RUNFILES_DIR/_repo_mapping"
  fi
  (
    cd "$RUNTIME_DIR"
    export RUNFILES_DIR="$RETAINED_RUNFILES_DIR"
    export JAVA_RUNFILES="$RUNFILES_DIR"
    export TEST_SRCDIR="$RUNFILES_DIR"
    export TEST_TMPDIR="$RUNTIME_DIR/tmp"
    export TEST_UNDECLARED_OUTPUTS_DIR="$RUNTIME_DIR/outputs"
    unset RUNFILES_MANIFEST_FILE TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR XML_OUTPUT_FILE
    export RULES_QUARKUS_WORKER_ENDPOINT="$ENDPOINT"
    exec setsid "$RETAINED_WORKSPACE_DIR/%{launcher}"
  ) </dev/null >"$RUNTIME_DIR/worker.log" 2>&1 &
  worker_pid=$!
  deadline=$((SECONDS + 120))
  until "$JAVA" -cp "$WORKER_JAR" "$WORKER_MAIN" probe "$ENDPOINT"; do
    if ! kill -0 "$worker_pid" 2>/dev/null || [ "$SECONDS" -ge "$deadline" ]; then
      cat "$RUNTIME_DIR/worker.log" >&2
      echo "ERROR: Quarkus test worker did not start" >&2
      exit 1
    fi
    sleep 0.2
  done
  echo "Quarkus runtime started: $IDENTITY"
  RUNTIME_REUSE_RESULT=started
  RUNTIME_REUSED=false
else
  echo "Quarkus runtime reused: $IDENTITY"
  RUNTIME_REUSE_RESULT=reused
  RUNTIME_REUSED=true
fi

# Bazel uploads this directory as test artifacts, independently of console output.
if [ -n "${TEST_UNDECLARED_OUTPUTS_DIR:-}" ]; then
  mkdir -p "$TEST_UNDECLARED_OUTPUTS_DIR"
  printf 'reused: %s\nresult: %s\nruntime identity: %s\n' \
    "$RUNTIME_REUSED" "$RUNTIME_REUSE_RESULT" "$IDENTITY" >"$TEST_UNDECLARED_OUTPUTS_DIR/runtime-reuse.txt"
fi

# Bazel's test setup concatenates .part files into its explicitly declared
# test.outputs_manifest/ANNOTATIONS action output (plain text, never zipped).
if [ -n "${TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR:-}" ]; then
  mkdir -p "$TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR"
  printf 'runtime-reuse.txt\nreused: %s\nresult: %s\nruntime identity: %s\n' \
    "$RUNTIME_REUSED" "$RUNTIME_REUSE_RESULT" "$IDENTITY" >"$TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR/runtime-reuse.part"
fi

REPORTS_DIR=$(mktemp -d "$TEST_TMPDIR/junit-console-reports.XXXXXX")
set +e
"$JAVA" -cp "$WORKER_JAR" "$WORKER_MAIN" execute "$ENDPOINT" \
  %{test_args} --reports-dir="$REPORTS_DIR" "$@"
FINAL_EXIT=$?
set -e

# Use the same report merger as the ordinary launcher.
source "${WORKSPACE_DIR}/%{reports_helper}"
if [ -n "${XML_OUTPUT_FILE:-}" ] && ! _write_bazel_test_xml "$XML_OUTPUT_FILE" "$REPORTS_DIR"; then
  echo "ERROR: Failed to write Bazel JUnit XML report" >&2
  if [ "$FINAL_EXIT" -eq 0 ]; then FINAL_EXIT=1; fi
fi
rm -rf "$REPORTS_DIR"
exit "$FINAL_EXIT"
