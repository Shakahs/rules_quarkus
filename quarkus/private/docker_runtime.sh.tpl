#!/usr/bin/env bash
set -euo pipefail
# Match goinit's daemon PATH, including Docker's network utilities in sbin.
export PATH="${PATH}:/usr/local/sbin:/usr/sbin:/sbin"
# The retained snapshotter must read credentials refreshed by later actions,
# rather than the first action's temporary HOME directory.
export DOCKER_CONFIG=/root/.docker
RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"

driver=$(docker info --format '{{.Driver}}' 2>/dev/null || true)
if [ -n "$driver" ] && [ "$driver" != soci ]; then
  echo "ERROR: Expected Docker's SOCI snapshotter, found $driver" >&2
  exit 1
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
  setsid nohup /usr/local/bin/soci-snapshotter-grpc \
    --config /etc/soci-snapshotter-grpc/config.toml \
    </dev/null >/var/log/quarkus-container-runtime/soci.log 2>&1 &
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
  echo "Docker runtime started: storage-driver=soci"
else
  echo "Docker runtime reused: storage-driver=soci"
fi

# Use the registry credentials already supplied by the executor. SOCI's upstream
# Docker keychain reads this same login configuration for range requests.
if [ -n "${IMG_REGISTRY_AUTH_HOST:-}" ]; then
  printf '%s' "$IMG_REGISTRY_AUTH_PASSWORD" | docker login \
    --username "$IMG_REGISTRY_AUTH_USERNAME" --password-stdin "$IMG_REGISTRY_AUTH_HOST"
fi
