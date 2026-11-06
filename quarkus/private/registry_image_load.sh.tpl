#!/usr/bin/env bash
set -euo pipefail
RUNFILES_DIR="${RUNFILES_DIR:-${TEST_SRCDIR:-${BASH_SOURCE[0]}.runfiles}}"
index_digest=$(cat "$RUNFILES_DIR/%{index_digest}")
reference='%{registry_repository}'"@$index_digest"
if [ -n "${IMG_REGISTRY_AUTH_HOST:-}" ]; then
  printf '%s' "$IMG_REGISTRY_AUTH_PASSWORD" | docker login \
    --username "$IMG_REGISTRY_AUTH_USERNAME" --password-stdin "$IMG_REGISTRY_AUTH_HOST"
fi
docker pull "$reference"
tag='%{tag}'
if [ -n '%{digest_tag_prefix}' ]; then
  manifest_digest=$(cat "$RUNFILES_DIR/%{manifest_digest}")
  tag='%{digest_tag_prefix}'":${manifest_digest#sha256:}"
fi
if [ -n "$tag" ]; then
  docker tag "$reference" "$tag"
fi
