#!/usr/bin/env bash
set -euo pipefail
export PATH="${PATH}:/usr/local/sbin:/usr/sbin:/sbin"
RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"
driver=$(docker info --format '{{.Driver}}' 2>/dev/null || true)
if [ -n "$driver" ] && [ "$driver" != overlayfs ]; then
  echo "ERROR: Expected Docker's overlayfs snapshotter, found $driver" >&2
  exit 1
fi
if [ -z "$driver" ]; then
  install -D -m 0644 "$RUNFILES_DIR/%{containerd_config}" /etc/containerd/config.toml
  install -D -m 0644 "$RUNFILES_DIR/%{docker_config}" /etc/docker/daemon.json
  mkdir -p /var/log/quarkus-container-runtime
  cd /
  setsid nohup containerd --config /etc/containerd/config.toml \
    </dev/null >/var/log/quarkus-container-runtime/containerd.log 2>&1 &
  deadline=$((SECONDS + 60))
  until ctr --address /run/containerd/containerd.sock version >/dev/null 2>&1; do
    if [ "$SECONDS" -ge "$deadline" ]; then
      cat /var/log/quarkus-container-runtime/containerd.log >&2
      exit 1
    fi
    sleep 0.2
  done
  setsid nohup dockerd --config-file /etc/docker/daemon.json \
    </dev/null >/var/log/quarkus-container-runtime/docker.log 2>&1 &
  until [ "$(docker info --format '{{.Driver}}' 2>/dev/null || true)" = overlayfs ]; do
    if [ "$SECONDS" -ge "$deadline" ]; then
      cat /var/log/quarkus-container-runtime/{containerd,docker}.log >&2
      exit 1
    fi
    sleep 0.2
  done
fi
