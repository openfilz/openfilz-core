#!/usr/bin/env bash
# Replaces one MinIO release tag with another in every tracked file of a git checkout.
#
#   bump-minio-refs.sh <old RELEASE.* tag> <new RELEASE.* tag> [checkout dir, default .]
#
# Used by .github/workflows/check-minio-release.yml (openfilz-core: ARG MINIO_REF in
# deploy/docker/minio/Dockerfile + the ghcr.io/openfilz/minio:<tag> references) and
# .github/workflows/build-minio.yml (openfilz-enterprise references, once the image is published).
# CHANGELOG.md keeps its history; the EE `core` submodule is left to its own repository.
# Binary files are skipped. Prints the files it changed; exits 1 when the old tag is not found
# anywhere, 2 when an argument is not a MinIO release tag.
set -euo pipefail

OLD="${1:?old tag}"
NEW="${2:?new tag}"
DIR="${3:-.}"

for tag in "$OLD" "$NEW"; do
  [[ "$tag" =~ ^RELEASE\.[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}-[0-9]{2}-[0-9]{2}Z$ ]] \
    || { echo "not a MinIO release tag: $tag" >&2; exit 2; }
done

cd "$DIR"
mapfile -t FILES < <(git grep -I -l -F "$OLD" -- . ':(exclude)CHANGELOG.md' ':(exclude)**/CHANGELOG.md' ':(exclude)core' || true)
if [ "${#FILES[@]}" -eq 0 ]; then
  echo "$OLD not found in $(pwd)" >&2
  exit 1
fi
# Tags only contain [A-Z0-9.:-]; escape the dots for sed.
sed -i "s/${OLD//./\\.}/${NEW}/g" "${FILES[@]}"
printf '%s\n' "${FILES[@]}"
