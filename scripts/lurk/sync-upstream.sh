#!/usr/bin/env bash
# Lurk fork: merge the latest ryykitty/twitch-patched branch into the current branch.
# Release files are resolved automatically: the fork keeps its own patches-bundle.json and patches-list.json
# (rewritten by release.sh), takes upstream's CHANGELOG.md, and sets gradle.properties to <upstream>-lurk.<n>.
# Prints status=current|merged|conflict (also to $GITHUB_OUTPUT). Exit 2 on conflicts, with the merge aborted and
# the conflicting files listed in .git/upstream-conflicts.txt.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
upstream_url=${UPSTREAM_URL:-https://github.com/ryykitty/twitch-patched.git}
upstream_branch=${UPSTREAM_BRANCH:-dev}
out() { echo "$1"; if [ -n "${GITHUB_OUTPUT:-}" ]; then echo "$1" >> "$GITHUB_OUTPUT"; fi; }

git remote get-url upstream > /dev/null 2>&1 || git remote add upstream "$upstream_url"
git fetch --quiet upstream "$upstream_branch"
ref="upstream/$upstream_branch"
if git merge-base --is-ancestor "$ref" HEAD; then out status=current; exit 0; fi

version_of() { sed -n 's/^version[[:space:]]*=[[:space:]]*//p' | tr -d '\r'; }
upstream_version=$(git show "$ref:gradle.properties" | version_of)
current_version=$(version_of < gradle.properties)
if [[ "$current_version" == "$upstream_version"-lurk.* ]]; then
    next="$upstream_version-lurk.$(( ${current_version##*-lurk.} + 1 ))"
else
    next="$upstream_version-lurk.1"
fi
out upstream_version="$upstream_version"
out version="$next"
git log --no-merges --format='- %h %s' "HEAD..$ref" > .git/upstream-commits.txt

git merge --no-ff --no-commit "$ref" > /dev/null 2>&1 || true
conflicted() { git ls-files -u -- "$1" | grep -q .; }
for file in patches-bundle.json patches-list.json; do
    if conflicted "$file"; then git checkout --ours -- "$file"; git add -- "$file"; fi
done
if conflicted CHANGELOG.md; then git checkout --theirs -- CHANGELOG.md; git add CHANGELOG.md; fi
if conflicted gradle.properties; then git checkout --theirs -- gradle.properties; fi
sed -i "s/^version[[:space:]]*=.*/version = $next/" gradle.properties
git add gradle.properties

conflicts=$(git diff --name-only --diff-filter=U)
if [ -n "$conflicts" ]; then
    printf '%s\n' "$conflicts" > .git/upstream-conflicts.txt
    git merge --abort
    out status=conflict
    exit 2
fi
git commit --quiet -m "chore: merge upstream v$upstream_version" -m "$(cat .git/upstream-commits.txt)"
out status=merged
