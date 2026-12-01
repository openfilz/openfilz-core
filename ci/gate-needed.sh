#!/usr/bin/env bash
# Does this pull request's change need its gate? Prints run=true or run=false (to $GITHUB_OUTPUT
# when set, else stdout); the workflow skips its heavy steps on false and the job stays green.
#
#   gate-needed.sh "<gate job name>" --skip '<ERE>'   # needed unless every file matches
#   gate-needed.sh "<gate job name>" --only '<ERE>'   # needed when one file matches
#
# "The change" is the diff from the PR's newest commit where the gate job passed (anything older
# was proven green there; a gate that passed by skipping proved the same of its own base) to the
# PR head; with no such commit, from the merge base with the PR's base branch. So a docs-only
# push after a red run still runs the gate: the code that failed is in the diff. With --skip, files
# under a src/ directory always count (an app serves its own Markdown and images).
#
# Env (from the workflow): GH_TOKEN (actions: read), GITHUB_REPOSITORY, HEAD_REF, HEAD_SHA,
# BASE_SHA (github.event.pull_request.{head.ref,head.sha,base.sha}). Needs a checkout with
# fetch-depth: 0. Not a pull request, or anything failing here (no gh, API error, unknown
# commit): run=true. This script can only ever skip a gate it is sure about.
# The same script lives in every openfilz repository with a PR gate; keep the copies identical.
set -uo pipefail

job="${1:?gate job name}"; mode="${2:?--skip or --only}"; re="${3:?a regular expression}"
out() { if [ -n "${GITHUB_OUTPUT:-}" ]; then echo "run=$1" >> "$GITHUB_OUTPUT"; else echo "run=$1"; fi; }
needed() { echo "gate needed: $*" >&2; out true; exit 0; }

[ -n "${HEAD_SHA:-}" ] && [ -n "${BASE_SHA:-}" ] || needed "not a pull request"
git cat-file -e "$HEAD_SHA^{commit}" 2>/dev/null || needed "head $HEAD_SHA not fetched (fetch-depth: 0?)"

base=""
if command -v gh >/dev/null 2>&1 && [ -n "${GH_TOKEN:-}" ] && [ -n "${HEAD_REF:-}" ]; then
  runs="$(gh api "repos/$GITHUB_REPOSITORY/actions/runs" -X GET -f branch="$HEAD_REF" \
            -f event=pull_request -f per_page=30 \
            --jq '.workflow_runs[] | "\(.id) \(.head_sha)"' 2>/dev/null)" || runs=""
  while read -r id sha; do
    [ -n "${sha:-}" ] && [ "$sha" != "$HEAD_SHA" ] || continue
    git merge-base --is-ancestor "$sha" "$HEAD_SHA" 2>/dev/null || continue
    names="$(gh api "repos/$GITHUB_REPOSITORY/actions/runs/$id/jobs" \
               --jq '.jobs[] | select(.conclusion == "success") | .name' 2>/dev/null)" || continue
    if printf '%s\n' "$names" | grep -qxF -- "$job"; then base="$sha"; break; fi
  done <<<"$runs"
fi
if [ -n "$base" ]; then
  echo "changes since ${base:0:12}, where \"$job\" last passed" >&2
else
  base="$(git merge-base "$BASE_SHA" "$HEAD_SHA" 2>/dev/null)" || needed "no merge base with ${BASE_SHA:0:12}"
  echo "changes since ${base:0:12}, the merge base with the base branch" >&2
fi

files="$(git diff --name-only "$base" "$HEAD_SHA")" || needed "git diff failed"
[ -n "$files" ] || { echo "no file changed" >&2; out false; exit 0; }
while IFS= read -r f; do
  if [ "$mode" = --only ]; then
    printf '%s\n' "$f" | grep -qE -- "$re" && needed "$f"
  else
    case "$f" in src/*|*/src/*) needed "$f (under src/)" ;; esac
    printf '%s\n' "$f" | grep -qE -- "$re" || needed "$f"
  fi
done <<<"$files"
echo "nothing in $(printf '%s\n' "$files" | wc -l) changed file(s) needs \"$job\"" >&2
out false
