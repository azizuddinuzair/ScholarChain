#!/usr/bin/env bash
# verify-tests-ran.sh - Stop and SubagentStop hook (constitutional, owned by factory-engineer).
#
# Blocks stopping (exit 2) when any tracked or untracked-but-not-ignored source file is newer
# than the test marker .claude/.last-test-run, or when source files exist and the marker does
# not. Source files are: *.scala, *.sbt, *.java, project/**, src/main/resources/** and
# src/test/resources/** (at any depth, for example modules/core/src/main/resources/**),
# config/**, and prompts/schemas/**. Files under any target/ directory are ignored.
# The marker is written only by the sbt markTestRun task at the end of a passing `sbt check`;
# protect-constitution.sh and a permission deny rule block agent tool writes to it (shell
# coverage is heuristic, docs/agents.md section 6).
#
# Exits 0 harmlessly when build.sbt does not exist (pre-build phases).
# Reviewer exemption: a SubagentStop from code-reviewer (agent_type) is not blocked, because
# that agent has no write or shell tools and can neither change source nor run tests.
#
# Known limits: deletions of source files are not detected (no mtime to compare); Claude Code
# overrides a Stop hook after a client-defined number of consecutive blocks
# (CLAUDE_CODE_STOP_HOOK_BLOCK_CAP), so the orchestrator must still check the test evidence.
set -euo pipefail

input="$(cat || true)"
jqr() { command -v jq >/dev/null 2>&1 && printf '%s' "$input" | jq -r "$1" 2>/dev/null || true; }

cwd="$(jqr '.cwd // empty')"
root="${CLAUDE_PROJECT_DIR:-${cwd:-$PWD}}"
cd "$root"

[[ -f build.sbt ]] || exit 0

event="$(jqr '.hook_event_name // empty')"
agent_type="$(jqr '.agent_type // empty')"
if [[ "$event" == "SubagentStop" && "$agent_type" == "code-reviewer" ]]; then
  exit 0
fi

marker=".claude/.last-test-run"

list_sources() {
  if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    git ls-files -z --cached --others --exclude-standard
  else
    find . \( -name .git -o -name target -o -name .bsp -o -name .metals -o -name .bloop \) -prune -o -type f -print0 \
      | sed -z 's#^\./##'
  fi
}

stale=()
while IFS= read -r -d '' f; do
  case "$f" in
    */target/*|target/*) continue ;;
    *.scala|*.sbt|*.java|project/*) ;;
    src/main/resources/*|*/src/main/resources/*|src/test/resources/*|*/src/test/resources/*) ;;
    config/*|prompts/schemas/*) ;;
    *) continue ;;
  esac
  [[ -f "$f" ]] || continue
  if [[ ! -f "$marker" || "$f" -nt "$marker" ]]; then
    stale+=("$f")
  fi
done < <(list_sources)

if (( ${#stale[@]} > 0 )); then
  {
    echo "BLOCKED by .claude/hooks/verify-tests-ran.sh"
    if [[ -f "$marker" ]]; then
      echo "What: ${#stale[@]} source file(s) changed after the last passing test run ($marker)."
    else
      echo "What: source files exist but the test marker $marker does not."
    fi
    echo "Why: work that changes Scala, Java, build, resource, configuration, or runtime-schema sources is not done until the repository test command passes."
    echo "Approved alternative: run 'sbt check' (it updates $marker only when tests pass), fix any failure, then report. If you cannot run tests, report STATUS: BLOCKED-ON with the owner who can."
    echo "Changed files (first 10):"
    printf '  %s\n' "${stale[@]:0:10}"
  } >&2
  exit 2
fi

exit 0
