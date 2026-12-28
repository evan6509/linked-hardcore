#!/usr/bin/env bash
# Sequential local invocations preserve the default Docker artifact path.
set -euo pipefail
cd "$(dirname "$0")/.."
target=${1:-26.2}
case "$target" in
  26.2) jar=fabric-mod/build/libs/fabric-mod-0.1.0.jar ;;
  26.3|26.4|26.4.1) jar="fabric-mod/build/$target/libs/fabric-mod-mc$target-0.1.0.jar" ;;
  *) echo 'Usage: bash scripts/package_target.sh [26.2|26.3|26.4|26.4.1]' >&2; exit 2 ;;
esac
./gradlew --no-daemon --max-workers=1 "-Pminecraft_version=$target" build
python3 scripts/check_fabric_jar.py --target "$target" "$jar"
