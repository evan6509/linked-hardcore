#!/usr/bin/env bash
# Sequential local invocations preserve the default Docker artifact path.
set -euo pipefail
cd "$(dirname "$0")/.."
target=${1:-26.2}
version=${2:-$(sed -n 's/^mod_version=//p' gradle.properties)}
case "$target" in
  26.2) jar="fabric-mod/build/libs/fabric-mod-$version.jar" ;;
  26.3|26.4|26.4.1) jar="fabric-mod/build/$target/libs/fabric-mod-mc$target-$version.jar" ;;
  *) echo 'Usage: bash scripts/package_target.sh [26.2|26.3|26.4|26.4.1] [version]' >&2; exit 2 ;;
esac
./gradlew --no-daemon --max-workers=1 "-Pminecraft_version=$target" "-Pmod_version=$version" build
velocity="velocity-plugin/build/libs/velocity-plugin-$version.jar"
python3 scripts/check_fabric_jar.py --target "$target" --version "$version" --velocity "$velocity" "$jar"

# Each CI job exports only its tested installable JAR. The default job also
# supplies the common proxy plugin, which is identical across all four builds.
out="build/release/$version/$target"
mkdir -p "$out"
cp "$jar" "$out/linked-hardcore-fabric-mc$target-$version.jar"
if [[ $target == 26.2 ]]; then
  cp "$velocity" "$out/linked-hardcore-velocity-$version.jar"
fi
