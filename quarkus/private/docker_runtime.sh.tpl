#!/usr/bin/env bash
set -euo pipefail
# Match goinit's daemon PATH, including Docker's network utilities in sbin.
export PATH="${PATH}:/usr/local/sbin:/usr/sbin:/sbin"
# The retained snapshotter must read credentials refreshed by later actions,
# rather than the first action's temporary HOME directory.
export DOCKER_CONFIG=/root/.docker
RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"
SOCI_LOG=/var/log/quarkus-container-runtime/soci.log
# UTC with milliseconds, as the Quarkus log and the snapshotter's log time their own lines.
log_runtime_phase() {
  echo "$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ) $*"
}

log_runtime_phase "Docker runtime: checking"
driver=$(docker info --format '{{.Driver}}' 2>/dev/null || true)
if [ -n "$driver" ] && [ "$driver" != soci ]; then
  echo "ERROR: Expected Docker's SOCI snapshotter, found $driver" >&2
  exit 1
fi
# The daemons outlive the action in a recycled VM, and their logs with them: record where this
# action's part of the snapshotter's log begins, before the action pulls any image. The Quarkus
# test launchers publish that part as the test output soci.log (test_reports.sh).
if [ -n "${TEST_TMPDIR:-}" ]; then
  if [ -n "$driver" ]; then
    stat -c %s "$SOCI_LOG" >"$TEST_TMPDIR/soci-log-offset"
  else
    echo 0 >"$TEST_TMPDIR/soci-log-offset"
  fi
fi
if [ -z "$driver" ]; then
  # A retained executable or daemon working directory must not hold /workspace
  # mounted when BuildBuddy recycles the VM.
  install -D -m 0755 "$RUNFILES_DIR/%{snapshotter}" /usr/local/bin/soci-snapshotter-grpc
  install -D -m 0644 "$RUNFILES_DIR/%{soci_config}" /etc/soci-snapshotter-grpc/config.toml
  install -D -m 0644 "$RUNFILES_DIR/%{containerd_config}" /etc/containerd/config.toml
  install -D -m 0644 "$RUNFILES_DIR/%{docker_config}" /etc/docker/daemon.json
  mkdir -p /var/log/quarkus-container-runtime
  cd /
  # Debug level logs the background fetcher's spans. Not log_fuse_operations: a line per file
  # operation of every container took most of a 2-vCPU guest's CPU.
  setsid nohup /usr/local/bin/soci-snapshotter-grpc \
    --config /etc/soci-snapshotter-grpc/config.toml \
    --log-level debug \
    </dev/null >"$SOCI_LOG" 2>&1 &
  setsid nohup containerd --config /etc/containerd/config.toml \
    </dev/null >/var/log/quarkus-container-runtime/containerd.log 2>&1 &
  deadline=$((SECONDS + 60))
  until ctr --address /run/containerd/containerd.sock plugins ls | awk '$1 == "io.containerd.snapshotter.v1" && $2 == "soci" && $NF == "ok" { found=1 } END { exit !found }'; do
    if [ "$SECONDS" -ge "$deadline" ]; then
      cat /var/log/quarkus-container-runtime/{soci,containerd}.log >&2
      exit 1
    fi
    sleep 0.2
  done
  setsid nohup dockerd --config-file /etc/docker/daemon.json \
    </dev/null >/var/log/quarkus-container-runtime/docker.log 2>&1 &
  until [ "$(docker info --format '{{.Driver}}' 2>/dev/null || true)" = soci ]; do
    if [ "$SECONDS" -ge "$deadline" ]; then
      cat /var/log/quarkus-container-runtime/{soci,containerd,docker}.log >&2
      exit 1
    fi
    sleep 0.2
  done
  log_runtime_phase "Docker runtime started: storage-driver=soci"
else
  log_runtime_phase "Docker runtime reused: storage-driver=soci"
fi

# Use the registry credentials already supplied by the executor. SOCI's upstream
# Docker keychain reads this same login configuration for range requests.
if [ -n "${IMG_REGISTRY_AUTH_HOST:-}" ]; then
  printf '%s' "$IMG_REGISTRY_AUTH_PASSWORD" | docker login \
    --username "$IMG_REGISTRY_AUTH_USERNAME" --password-stdin "$IMG_REGISTRY_AUTH_HOST"
fi
