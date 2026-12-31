#!/usr/bin/env bash
# Run only after the entire main build matrix has succeeded.
set -euo pipefail
[[ ${1:-} == --verify-only || ${GITHUB_EVENT_NAME:-} == push && ${GITHUB_REF:-} == refs/heads/main ]] || {
  echo "Releases require a push to main" >&2
  exit 1
}
: "${MOD_VERSION:?}"
[[ $MOD_VERSION =~ ^0\.1\.[0-9]+$ ]] || { echo "Invalid release version" >&2; exit 1; }
tag="v$MOD_VERSION"
proxy="dist/linked-hardcore-velocity-$MOD_VERSION.jar"
server="dist/linked-hardcore-server-$MOD_VERSION.jar"
python3 - "$server" "$MOD_VERSION" <<'PY'
from pathlib import Path
import sys
from zipfile import ZipFile

path, version = sys.argv[1:]
template = Path("server-plugin/src/main/resources/plugin.yml").read_text()
with ZipFile(path) as jar:
    if jar.read("plugin.yml").decode() != template.replace("${version}", version):
        raise SystemExit(f"Unexpected server descriptor or version in {path}")
    for entry in ("config.yml", "dev/linkedhardcore/common/CheckpointJson.class",
                  "dev/linkedhardcore/server/LinkedLivesPlugin.class",
                  "dev/linkedhardcore/server/RegionPlatform.class"):
        if not jar.read(entry):
            raise SystemExit(f"Missing server plugin content in {path}")
    if jar.testzip() is not None:
        raise SystemExit(f"Corrupt server plugin JAR {path}")
PY
assets=("$proxy" "$server")
for target in 26.2 26.3 26.4 26.4.1; do
  jar="dist/linked-hardcore-fabric-mc$target-$MOD_VERSION.jar"
  python3 scripts/check_fabric_jar.py --target "$target" --version "$MOD_VERSION" --velocity "$proxy" "$jar"
  assets+=("$jar")
done

jars=(dist/*.jar)
[[ ${#jars[@]} == ${#assets[@]} ]] || { echo "Unexpected JARs in release" >&2; exit 1; }
if [[ ${1:-} == --verify-only ]]; then exit 0; fi
: "${GH_REPO:?}" "${GITHUB_SHA:?}"
assets+=(dist/SHA256SUMS)
(cd dist && sha256sum --check --strict SHA256SUMS)

# Never reuse a tag from another commit. Matching refs returns [] for a new tag.
repo="repos/$GH_REPO"
existing=$(gh api "$repo/git/matching-refs/tags/$tag" --jq ".[] | select(.ref == \"refs/tags/$tag\") | .object.sha")
if [[ -n $existing && $existing != "$GITHUB_SHA" ]]; then
  echo "$tag already points to another commit" >&2
  exit 1
fi

# A rerun may resume only a draft targeting this exact commit.
release=$(gh api --paginate "$repo/releases?per_page=100" --jq ".[] | select(.tag_name == \"$tag\") | {draft, target_commitish}")
if [[ -n $release ]]; then
  jq -e --arg sha "$GITHUB_SHA" '.target_commitish == $sha' <<<"$release" >/dev/null
else
  gh release create "$tag" --draft --target "$GITHUB_SHA" \
    --title "Linked Hardcore $tag" --generate-notes \
    --notes "Use Java 25. For Fabric, install one matching Fabric JAR per backend, the matching Fabric API and the Velocity JAR on the proxy. FabricProxy-Lite is bundled. See the [version matrix](https://github.com/$GH_REPO/blob/$GITHUB_SHA/README.md#version-matrix). For Spigot, Paper, Purpur or Folia, use the separate server JAR and follow the [server plugin instructions](https://github.com/$GH_REPO/blob/$GITHUB_SHA/server-plugin/README.md). The server plugin cannot reset worlds."
fi

if [[ -z $release || $(jq -r .draft <<<"$release") == true ]]; then
  gh release upload "$tag" "${assets[@]}" --clobber
  verify_dir=$(mktemp -d)
  trap 'rm -rf "$verify_dir"' EXIT
  gh release download "$tag" --dir "$verify_dir"
  diff -qr dist "$verify_dir"
  latest=false
  if [[ $(gh api "$repo/commits/main" --jq .sha) == "$GITHUB_SHA" ]]; then latest=true; fi
  gh release edit "$tag" --draft=false --latest="$latest"
fi

# Verify the live release, including every expected asset, before reporting success.
published_sha=$(gh api "$repo/git/ref/tags/$tag" --jq .object.sha)
if [[ $published_sha != "$GITHUB_SHA" ]]; then
  echo "Published tag $tag does not point to the tested commit" >&2
  exit 1
fi
published=$(gh api "$repo/releases/tags/$tag")
for file in "${assets[@]}"; do
  jq -e --arg name "${file##*/}" --arg digest "sha256:$(sha256sum "$file" | cut -d' ' -f1)" '
    .draft == false and .prerelease == false and
    any(.assets[]; .name == $name and .state == "uploaded" and .digest == $digest)
  ' <<<"$published" >/dev/null || { echo "Release verification failed for $file" >&2; exit 1; }
done
