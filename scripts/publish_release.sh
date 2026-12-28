#!/usr/bin/env bash
# Run only after the entire main build matrix has succeeded.
set -euo pipefail
[[ ${GITHUB_EVENT_NAME:-} == push && ${GITHUB_REF:-} == refs/heads/main ]] || {
  echo "Releases require a push to main" >&2
  exit 1
}
: "${GH_REPO:?}" "${GITHUB_SHA:?}" "${MOD_VERSION:?}"
tag="v$MOD_VERSION"
proxy="dist/linked-hardcore-velocity-$MOD_VERSION.jar"
assets=("$proxy")
for target in 26.2 26.3 26.4 26.4.1; do
  jar="dist/linked-hardcore-fabric-mc$target-$MOD_VERSION.jar"
  python3 scripts/check_fabric_jar.py --target "$target" --version "$MOD_VERSION" --velocity "$proxy" "$jar"
  assets+=("$jar")
done

# Never reuse a tag from another commit. Matching refs returns [] for a new tag.
repo="repos/$GH_REPO"
existing=$(gh api "$repo/git/matching-refs/tags/$tag" --jq ".[] | select(.ref == \"refs/tags/$tag\") | .object.sha")
if [[ -n $existing && $existing != "$GITHUB_SHA" ]]; then
  echo "$tag already points to another commit" >&2
  exit 1
fi

# gh creates a draft, uploads all files and publishes it. Recover interrupted
# uploads only on our own draft. A successful re-run leaves published files intact.
release=$(gh api --paginate "$repo/releases?per_page=100" --jq ".[] | select(.tag_name == \"$tag\") | {draft, target_commitish}")
if [[ -n $release ]]; then
  if [[ $(jq -r .draft <<<"$release") == true ]]; then
    jq -e --arg sha "$GITHUB_SHA" '.target_commitish == $sha' <<<"$release" >/dev/null
    gh release upload "$tag" "${assets[@]}" --clobber
    gh release edit "$tag" --draft=false
  fi
else
  gh release create "$tag" "${assets[@]}" --target "$GITHUB_SHA" \
    --title "Linked Hardcore $tag" --generate-notes \
    --notes "Install one matching Fabric JAR per backend and the Velocity JAR on the proxy. Use Java 25 and the matching Fabric API. FabricProxy-Lite is bundled. See the [version matrix](https://github.com/$GH_REPO/blob/$GITHUB_SHA/README.md#version-matrix)."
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
