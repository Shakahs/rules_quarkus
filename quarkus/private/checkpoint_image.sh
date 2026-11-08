#!/usr/bin/env bash
# The compressed image is a declared Bazel output; unpacked images stay on executor scratch.
# LZ4, tar and b3sum are declared executable tools supplied by the test rule.

compress_checkpoint_image() {
  local image_dir="$1" checkpoint_output="$2" checkpoint_cache="$3" checkpoint_digest
  log_launcher_phase "compressing checkpoint image with lz4 -T0"
  "$CHECKPOINT_TAR" --sparse -C "$image_dir" -cf - . |
    "$CHECKPOINT_LZ4" -T0 - "$checkpoint_output/image.tar.lz4"
  log_launcher_phase "checkpoint compressed: $(du -sh "$checkpoint_output/image.tar.lz4" | cut -f1)"
  checkpoint_digest=$("$CHECKPOINT_B3SUM" --no-names "$checkpoint_output/image.tar.lz4")
  mkdir -p "$checkpoint_cache"
  if [ ! -d "$checkpoint_cache/$checkpoint_digest" ]; then
    mv "$image_dir" "$checkpoint_cache/$checkpoint_digest"
  fi
}

restore_checkpoint_image() {
  local checkpoint_input="$1" checkpoint_cache="$2" checkpoint_digest unpack_directory
  # Hash the actual input, including on reuse, so different checkpoints never share an image.
  checkpoint_digest=$("$CHECKPOINT_B3SUM" --no-names "$checkpoint_input/image.tar.lz4")
  CHECKPOINT_IMAGE_DIR="$checkpoint_cache/$checkpoint_digest"
  if [ -s "$CHECKPOINT_IMAGE_DIR/core.img" ]; then
    log_launcher_phase "reusing unpacked checkpoint $checkpoint_digest"
    return
  fi
  mkdir -p "$checkpoint_cache"
  unpack_directory=$(mktemp -d "$checkpoint_cache/.unpack.XXXXXX")
  log_launcher_phase "decompressing checkpoint $checkpoint_digest"
  if ! "$CHECKPOINT_LZ4" -dc "$checkpoint_input/image.tar.lz4" |
    "$CHECKPOINT_TAR" -C "$unpack_directory" -xf -; then
    rm -rf "$unpack_directory"
    return 1
  fi
  if [ ! -s "$unpack_directory/core.img" ]; then
    echo "ERROR: unpacked checkpoint has no core.img" >&2
    rm -rf "$unpack_directory"
    return 1
  fi
  # Only a completely extracted image becomes reusable. Keep it after JVM exit: Warp maps it
  # read-only, and the next action restoring this BLAKE3 identity can use the same files.
  mv "$unpack_directory" "$CHECKPOINT_IMAGE_DIR"
  log_launcher_phase "checkpoint decompressed: $checkpoint_digest"
}
