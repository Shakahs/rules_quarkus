#!/usr/bin/env bash
# Use Bazel-prepared containerd snapshots directly from the workspace.
set -euo pipefail
export PATH="$PATH:/usr/local/sbin:/usr/sbin:/sbin"
runtime_directory=/run/quarkus-input-container-runtime
log_runtime_phase() {
  echo "$(date -u +%Y-%m-%dT%H:%M:%S.%3NZ) $*"
}
if [ "$1" = stop ]; then
  for daemon in docker containerd; do
    if [ -f "$runtime_directory/$daemon.pid" ]; then
      daemon_pid=$(cat "$runtime_directory/$daemon.pid")
      kill -TERM "$daemon_pid" 2>/dev/null || true
      deadline=$((SECONDS + 60))
      while kill -0 "$daemon_pid" 2>/dev/null; do
        test "$SECONDS" -lt "$deadline"
        sleep 0.1
      done
      rm "$runtime_directory/$daemon.pid"
    fi
  done
  umount /var/lib/containerd
  log_runtime_phase 'Containerd input store unmounted'
  exit 0
fi

container_store=$(realpath -e "$2")
if mountpoint -q /var/lib/containerd; then
  store_device=$(findmnt --noheadings --output SOURCE --target /var/lib/containerd)
  test "$(cat "/sys/class/block/${store_device##*/}/loop/backing_file")" = "$container_store"
  test "$(docker info --format '{{.Driver}}')" = overlayfs
  log_runtime_phase 'Docker runtime already running from the mounted Bazel input store'
  exit 0
fi
mkdir -p "$runtime_directory" /var/lib/containerd /var/log/quarkus-container-runtime
mount -o loop "$container_store" /var/lib/containerd
log_runtime_phase "Prepared containerd filesystem mounted directly: $container_store -> /var/lib/containerd"
cat >"$runtime_directory/containerd.toml" <<'EOF'
version = 3
root = "/var/lib/containerd"
state = "/run/containerd"
disabled_plugins = ["io.containerd.cri.v1.images", "io.containerd.cri.v1.runtime"]
[grpc]
address = "/run/containerd/containerd.sock"
EOF
cat >"$runtime_directory/docker.json" <<'EOF'
{
  "containerd": "/run/containerd/containerd.sock",
  "features": {"containerd-snapshotter": true},
  "storage-driver": "overlayfs"
}
EOF
# Retained daemons must not hold the action's working directory open during workspace release.
cd /
setsid nohup containerd --config "$runtime_directory/containerd.toml" \
  </dev/null >/var/log/quarkus-container-runtime/containerd.log 2>&1 &
echo $! >"$runtime_directory/containerd.pid"
deadline=$((SECONDS + 60))
until ctr --address /run/containerd/containerd.sock version >/dev/null 2>&1; do
  if [ "$SECONDS" -ge "$deadline" ]; then
    cat /var/log/quarkus-container-runtime/containerd.log >&2
    exit 1
  fi
  sleep 0.2
done
setsid nohup dockerd --config-file "$runtime_directory/docker.json" \
  </dev/null >/var/log/quarkus-container-runtime/docker.log 2>&1 &
echo $! >"$runtime_directory/docker.pid"
until [ "$(docker info --format '{{.Driver}}' 2>/dev/null || true)" = overlayfs ]; do
  if [ "$SECONDS" -ge "$deadline" ]; then
    cat /var/log/quarkus-container-runtime/{containerd,docker}.log >&2
    exit 1
  fi
  sleep 0.2
done
log_runtime_phase 'Docker runtime started: storage-driver=overlayfs; images from Bazel inputs'
