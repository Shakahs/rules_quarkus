#!/usr/bin/env bash
set -euo pipefail

# The helper logs Docker in here for both CLI pulls and the retained SOCI
# keychain. Export it in this process too: child exports do not reach a parent.
export DOCKER_CONFIG=/root/.docker
RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"
HOST_WORKSPACE_DIR="${RUNFILES_DIR}/%{workspace}"
IDENTITY=$(cat "${HOST_WORKSPACE_DIR}/%{image_digest}")
REUSE_RUNTIME=%{reuse_runtime}
CONTAINER_NAME="quarkus-test-${IDENTITY#sha256:}"
ENDPOINT=/tmp/quarkus/worker.sock
INDEX_DIGEST=$(cat "${HOST_WORKSPACE_DIR}/%{index_digest}")
IMAGE_REFERENCE='%{image_tag}'"@$INDEX_DIGEST"
"${HOST_WORKSPACE_DIR}/%{docker_runtime}"

_record_runtime_reuse() {
  local reused="$1" result="$2"
  local evidence
  printf -v evidence 'reused: %s\nresult: %s\n' "$reused" "$result"
  if [ "$result" != reuse-disabled ]; then
    evidence+=$(printf 'runtime identity: %s\n' "$IDENTITY")
    evidence+=$'\n'
  fi
  if [ -n "${TEST_UNDECLARED_OUTPUTS_DIR:-}" ]; then
    mkdir -p "$TEST_UNDECLARED_OUTPUTS_DIR"
    printf '%s' "$evidence" >"$TEST_UNDECLARED_OUTPUTS_DIR/runtime-reuse.txt"
  fi
  if [ -n "${TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR:-}" ]; then
    mkdir -p "$TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR"
    printf 'runtime-reuse.txt\n%s' "$evidence" >"$TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR/runtime-reuse.part"
  fi
}

# Keep evidence even if loading or starting the runtime fails.
_record_runtime_reuse false startup-failed

if [ "$REUSE_RUNTIME" = false ]; then
  CONTAINER_NAME+="-once-$$"
fi

if [ "$REUSE_RUNTIME" = true ] && docker exec "$CONTAINER_NAME" /quarkus/client probe "$ENDPOINT" 2>/dev/null; then
  echo "Quarkus runtime reused: $IDENTITY"
  _record_runtime_reuse true reused
else
  # Docker owns retained root filesystems; no retained process mounts /workspace.
  if [ "$REUSE_RUNTIME" = true ]; then
    while IFS= read -r previous; do
      if [ -n "$previous" ]; then
        docker exec "$previous" /quarkus/client stop "$ENDPOINT" || true
        docker rm --force "$previous"
      fi
    done < <(docker ps -aq --filter label=rules.quarkus.test-runtime=true)
  fi
  docker pull "$IMAGE_REFERENCE"
  docker run --detach --name "$CONTAINER_NAME" \
    --label rules.quarkus.test-runtime=true \
    --network host --user 0 \
    --mount type=bind,src=/var/run/docker.sock,dst=/var/run/docker.sock \
    "$IMAGE_REFERENCE"
  deadline=$((SECONDS + 180))
  until docker exec "$CONTAINER_NAME" /quarkus/client probe "$ENDPOINT" 2>/dev/null; do
    if [ "$(docker inspect --format '{{.State.Running}}' "$CONTAINER_NAME")" != true ] || [ "$SECONDS" -ge "$deadline" ]; then
      docker logs "$CONTAINER_NAME" >&2
      df -h / >&2 || true
      tail -n 80 /var/log/quarkus-container-runtime/{soci,containerd,docker}.log >&2 || true
      echo "ERROR: Quarkus container test runtime did not start" >&2
      exit 1
    fi
    sleep 0.2
  done
  echo "Quarkus runtime started: $IDENTITY"
  if [ "$REUSE_RUNTIME" = true ]; then
    _record_runtime_reuse false started
  else
    _record_runtime_reuse false reuse-disabled
  fi
fi

HOST_TEST_TMPDIR="$TEST_TMPDIR"
HOST_OUTPUTS_DIR="${TEST_UNDECLARED_OUTPUTS_DIR:-}"
HOST_XML_OUTPUT_FILE="${XML_OUTPUT_FILE:-}"
REPORTS_DIR=$(mktemp -d "$HOST_TEST_TMPDIR/junit-console-reports.XXXXXX")
docker exec "$CONTAINER_NAME" mkdir -p \
  /tmp/quarkus/request/tmp /tmp/quarkus/request/outputs /tmp/quarkus/request/reports

# The client forwards this action's environment through the existing worker API.
# Runfile references resolve inside the image; writable outputs stay in Docker's rootfs.
WORKSPACE_DIR="/quarkus/runfiles/%{workspace}"
%{runfiles_env}
docker_environment=()
while IFS= read -r -d '' entry; do
  docker_environment+=(--env "$entry")
done < <(env -0)
docker_environment+=(
  --env RUNFILES_DIR=/quarkus/runfiles
  --env TEST_SRCDIR=/quarkus/runfiles
  --env TEST_TMPDIR=/tmp/quarkus/request/tmp
  --env TEST_UNDECLARED_OUTPUTS_DIR=/tmp/quarkus/request/outputs
  --env TEST_UNDECLARED_OUTPUTS_ANNOTATIONS_DIR=/tmp/quarkus/request/annotations
  --env XML_OUTPUT_FILE=/tmp/quarkus/request/test.xml
  --env HOME=/root
  --env DOCKER_HOST=unix:///var/run/docker.sock
)
set +e
docker exec "${docker_environment[@]}" "$CONTAINER_NAME" /quarkus/client execute "$ENDPOINT" \
  %{test_args} --reports-dir=/tmp/quarkus/request/reports "$@"
FINAL_EXIT=$?
set -e
if [ "$FINAL_EXIT" -ne 0 ]; then
  while IFS= read -r service_container; do
    if [ -n "$service_container" ]; then
      docker inspect --format '{{.Name}} mounts: {{json .Mounts}}' "$service_container" >&2 || true
      docker logs --tail 40 "$service_container" >&2 || true
    fi
  done < <(docker ps -aq --filter label=com.docker.compose.service)
fi

# Copy this request's results after execution, without a persistent workspace mount.
docker cp "$CONTAINER_NAME:/tmp/quarkus/request/reports/." "$REPORTS_DIR"
docker cp "$CONTAINER_NAME:/tmp/quarkus/request/tmp/." "$HOST_TEST_TMPDIR"
if [ -n "$HOST_OUTPUTS_DIR" ]; then
  docker cp "$CONTAINER_NAME:/tmp/quarkus/request/outputs/." "$HOST_OUTPUTS_DIR"
fi
docker exec "$CONTAINER_NAME" rm -rf /tmp/quarkus/request

source "${HOST_WORKSPACE_DIR}/%{reports_helper}"
if [ -n "$HOST_XML_OUTPUT_FILE" ] && ! _write_bazel_test_xml "$HOST_XML_OUTPUT_FILE" "$REPORTS_DIR"; then
  echo "ERROR: Failed to write Bazel JUnit XML report" >&2
  if [ "$FINAL_EXIT" -eq 0 ]; then FINAL_EXIT=1; fi
fi
rm -rf "$REPORTS_DIR"
if [ "$REUSE_RUNTIME" = false ]; then
  docker exec "$CONTAINER_NAME" /quarkus/client stop "$ENDPOINT"
  docker rm --force "$CONTAINER_NAME"
fi
exit "$FINAL_EXIT"
