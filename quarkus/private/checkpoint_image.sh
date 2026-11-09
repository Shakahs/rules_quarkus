#!/usr/bin/env bash
# The declared SquashFS output is mounted directly; the kernel decompresses reads.

compress_checkpoint_image() {
  local image_dir="$1" checkpoint_output="$2"
  log_launcher_phase "compressing checkpoint image with SquashFS/zstd"
  "$CHECKPOINT_MKSQUASHFS" "$image_dir" "$checkpoint_output/image.squashfs" \
    -comp zstd -b 1M -processors "$(nproc)" -mem 2G -noappend -no-progress \
    -mkfs-time 0 -all-time 0
  log_launcher_phase "checkpoint compressed: $(du -sh "$checkpoint_output/image.squashfs" | cut -f1)"
}

mount_checkpoint_image() {
  local checkpoint_input="$1" checkpoint_image
  CHECKPOINT_IMAGE_DIR="$2"
  checkpoint_image=$(realpath -e "$checkpoint_input/image.squashfs")
  mkdir -p "$CHECKPOINT_IMAGE_DIR"
  mount -t squashfs -o loop,ro "$checkpoint_image" "$CHECKPOINT_IMAGE_DIR"
  if [ ! -s "$CHECKPOINT_IMAGE_DIR/core.img" ]; then
    echo "ERROR: mounted checkpoint has no core.img" >&2
    return 1
  fi
  log_launcher_phase "checkpoint mounted directly: $checkpoint_image -> $CHECKPOINT_IMAGE_DIR (SquashFS/zstd)"
}

unmount_checkpoint_image() {
  if [ -n "${CHECKPOINT_IMAGE_DIR:-}" ] && mountpoint -q "$CHECKPOINT_IMAGE_DIR"; then
    umount "$CHECKPOINT_IMAGE_DIR" || return
    rmdir "$CHECKPOINT_IMAGE_DIR" || return
    log_launcher_phase "checkpoint image unmounted"
  fi
}
