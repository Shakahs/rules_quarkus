#!/usr/bin/env bash
# Use Bazel-prepared containerd snapshots directly from the workspace.
set -euo pipefail
export PATH="$PATH:/usr/local/sbin:/usr/sbin:/sbin"
runtime_directory=/run/quarkus-input-container-runtime
image_directory=/var/lib/quarkus-container-images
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
  metadata_device=$(findmnt --noheadings --output SOURCE --target /var/lib/containerd)
  umount /var/lib/containerd
  losetup --detach "$metadata_device"
  umount "$image_directory"
  log_runtime_phase 'Containerd metadata and compressed image inputs unmounted'
  exit 0
fi

container_store=$(realpath -e "$2")
container_metadata=$(realpath -e "$3")
if mountpoint -q /var/lib/containerd; then
  store_device=$(findmnt --noheadings --output SOURCE --target /var/lib/containerd)
  test "$(cat "/sys/class/block/${store_device##*/}/loop/backing_file")" = "$container_metadata"
  store_device=$(findmnt --noheadings --output SOURCE --target "$image_directory")
  test "$(cat "/sys/class/block/${store_device##*/}/loop/backing_file")" = "$container_store"
  test "$(findmnt --noheadings --output FSTYPE --target "$image_directory")" = squashfs
  test "$(docker info --format '{{.Driver}}')" = overlayfs
  log_runtime_phase 'Docker runtime already running from the mounted Bazel input store'
  exit 0
fi
mkdir -p "$runtime_directory" /var/lib/containerd "$image_directory" /var/log/quarkus-container-runtime
# A refused mount names only its device; the loop devices, mounts and kernel log say what holds it.
report_refused_mount() {
  local status=$?
  echo "Mounting the container store failed (exit $status). Loop devices:" >&2
  losetup --list --output NAME,BACK-FILE,BACK-INO,AUTOCLEAR,RO >&2 || true
  echo 'Mounts:' >&2
  findmnt --list --output TARGET,SOURCE,FSTYPE,OPTIONS >&2 || true
  echo 'Backing files:' >&2
  stat --dereference --format '%n inode=%i size=%s' "$container_store" "$container_metadata" >&2 || true
  echo 'Kernel log:' >&2
  dmesg | tail -n 40 >&2 || true
  exit "$status"
}
# A start that failed after mounting the images leaves them mounted without the metadata, and a recycled runner's
# snapshot keeps that state: the images this store holds are used as they are mounted, any others unmounted.
if mountpoint -q "$image_directory"; then
  image_device=$(findmnt --noheadings --output SOURCE --target "$image_directory")
  if [ "$(cat "/sys/class/block/${image_device##*/}/loop/backing_file")" != "$container_store" ]; then
    umount "$image_directory"
  fi
fi
if ! mountpoint -q "$image_directory"; then
  mount -t squashfs -o loop,ro "$container_store" "$image_directory" || report_refused_mount
fi
# The kernel refuses a writable mount of a block device another writer holds open, and `mount -o loop` holds the
# loop device it sets up open for writing while it mounts it. losetup closes the device before the mount opens it;
# `stop` detaches it after unmounting.
metadata_device=$(losetup --find --show "$container_metadata") || report_refused_mount
mount -t ext4 "$metadata_device" /var/lib/containerd || report_refused_mount
log_runtime_phase "Compressed image filesystem mounted directly: $container_store -> $image_directory (SquashFS/zstd)"
log_runtime_phase "Writable containerd metadata mounted directly: $container_metadata -> /var/lib/containerd"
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
  "experimental": true,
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
