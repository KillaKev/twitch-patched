#!/usr/bin/env bash
# Lurk fork: build, test and publish the version in gradle.properties.
# Usage: scripts/lurk/release.sh "Changelog line for this version" [--dry-run]
# Needs JAVA_HOME (21), ANDROID_HOME, node, gh signed in, and GITHUB_ACTOR/GITHUB_TOKEN for the Morphe Gradle plugin.
# Publishes to both main and dev of the fork remote (FORK_REMOTE, default "mine"). COMMIT_TRAILER is appended to
# the release commit message when set.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
notes=${1:?changelog line required}
dry_run=${2:-}
remote=${FORK_REMOTE:-mine}
repo=${FORK_REPO:-KillaKev/twitch-patched}
version=$(sed -n 's/^version[[:space:]]*=[[:space:]]*//p' gradle.properties | tr -d '\r')
tag="v$version"
gradle=./gradlew
if [ "${OS:-}" = Windows_NT ]; then gradle=./gradlew.bat; fi

"$gradle" :patches:buildAndroid :patches:generatePatchesList :patches:test :extensions:twitch:testDebugUnitTest \
    --console=plain --no-daemon
node --test scripts/tests/react-native-*.test.cjs
bundle="patches/build/libs/patches-$version.mpp"
test -s "$bundle"

py=
for candidate in python3 python; do
    if "$candidate" -c 'import json' > /dev/null 2>&1; then py=$candidate; break; fi
done
[ -n "$py" ] || { echo "python is required" >&2; exit 1; }
"$py" scripts/lurk/bundle_json.py "$version" "$tag" "$repo" "$notes"

git add gradle.properties patches-bundle.json patches-list.json
trailer=()
if [ -n "${COMMIT_TRAILER:-}" ]; then trailer=(-m "$COMMIT_TRAILER"); fi
git commit --quiet -m "chore: release $tag" "${trailer[@]}" || true
if [ "$dry_run" = --dry-run ]; then echo "dry run: built $bundle and updated patches-bundle.json, not published"; exit 0; fi
git push --quiet "$remote" HEAD:main HEAD:dev
gh release create "$tag" "$bundle" -R "$repo" --target main --prerelease --title "$tag" --notes "$notes"
echo "published $tag"
