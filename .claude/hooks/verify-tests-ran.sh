#!/usr/bin/env bash
# verify-tests-ran.sh - Stop and SubagentStop hook (constitutional, owned by factory-engineer).
#
# Blocks stopping (exit 2) when any tracked or untracked-but-not-ignored code file is newer
# than the test marker .claude/.last-test-run, or when code files exist and the marker does
# not. Detected files are: *.scala, *.sbt, *.java, project/**, src/main/resources/** and
# src/test/resources/** (at any depth, for example modules/core/src/main/resources/**),
# config/**, prompts/** (amendment 7 repair 01; was prompts/schemas/**), docker/** (amendment
# 7 repair 01), and, for classification only, docs/** and *.md files at any depth. Files under
# any target/ directory are ignored. Root build dotfiles (.scalafmt.conf, .jvmopts, .sbtopts,
# and the like) are not detected (carried limitation).
# The marker is written only by the sbt markTestRun task at the end of a passing `sbt check`;
# protect-constitution.sh and a permission deny rule block agent tool writes to it (shell
# coverage is heuristic, docs/agents.md section 6). This hook never writes or refreshes the
# marker and never reads .env files or other secret material.
#
# Amendment 7 (docs/agents.md section 5, decision 24):
# - Every stale detected path is classified (repair 01, ruling R4). "docs-only" means a path
#   under docs/, or a *.md file outside any src/ directory and outside prompts/ (so module
#   README files such as modules/x/README.md are docs-only). A path is always "code" when it
#   is a *.scala, *.sbt, or *.java file, lies under any src/ directory, or lies under prompts/
#   (prompts/**, including *.md, is loaded by code and tests), project/, or config/ (project/
#   and config/ were detected as code before amendment 7, so their *.md files stay code and
#   no earlier block is lost). Every other detected path, including docker/** and any unknown
#   path, is "code" (fail-closed). When every stale path is docs-only, the stop is allowed
#   silently. A change set with at least one stale code path is never docs-only.
# - stop_hook_active (a boolean in the Stop and SubagentStop input) counts only when it is the
#   JSON boolean true. Missing, false, a string, or unparseable input counts as false.
# - The hook keeps no state between calls; it decides from stop_hook_active alone (repair 01,
#   ruling R2):
#   - Stale or missing marker with code changes and stop_hook_active false: blocked (exit 2),
#     with the same message as before amendment 7. Claude Code sends false when the stop
#     attempt does not follow a stop-hook block in the same turn, so the first stop attempt
#     after a code edit with a stale or missing marker is blocked. This is the floor invariant.
#   - Stale or missing marker with code changes and stop_hook_active true: allowed (exit 0)
#     with a visible warning, as {"systemMessage": "..."} on stdout and the same text on
#     stderr. Claude Code sends true on every further stop attempt in that turn, while it is
#     continuing because of a stop-hook block, so every such attempt is allowed with the warning,
#     including attempts made after further code edits during that continuation. The warning
#     says that tests were not verified after the last code edit and that the step report, the
#     reviewer, and the human gate must record it. This replaces the earlier repeated blocks,
#     which looped until Claude Code's own block cap (Phase 9 incident I9, deferred item D73).
#
# Exits 0 harmlessly when build.sbt does not exist (pre-build phases).
# Reviewer exemption: a SubagentStop from code-reviewer (agent_type) is not blocked, because
# that agent has no write or shell tools and can neither change source nor run tests.
#
# Known limits: deletions of source files are not detected (no mtime to compare); the
# stop_hook_active and agent_type fields are trusted as Claude Code sends them; without jq,
# stop_hook_active cannot be read and every stale stop is blocked (fail-closed); Claude Code
# still overrides a Stop hook after a client-defined number of consecutive blocks
# (CLAUDE_CODE_STOP_HOOK_BLOCK_CAP). The orchestrator must still check the observed sbt check
# output in each report.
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

# Only the JSON boolean true counts; anything else (missing, false, "true" as a string,
# unparseable input, or jq not installed) leaves stop_hook_active false.
stop_hook_active=false
if [[ "$(jqr 'if .stop_hook_active == true then "yes" else "no" end')" == "yes" ]]; then
  stop_hook_active=true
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

# is_docs_only PATH: true only for documentation that can never be code (amendment 7,
# repair 01 ruling R4). Order matters: the code rules come first.
is_docs_only() {
  case "$1" in
    *.scala|*.sbt|*.java) return 1 ;;
    src/*|*/src/*) return 1 ;;
    prompts/*|project/*|config/*) return 1 ;;
    docs/*) return 0 ;;
    *.md) return 0 ;;
    *) return 1 ;;
  esac
}

stale=()       # stale code paths (block or warn)
docs_stale=()  # stale docs-only paths (never block or warn on their own)
while IFS= read -r -d '' f; do
  case "$f" in
    */target/*|target/*) continue ;;
    *.scala|*.sbt|*.java|project/*) ;;
    src/main/resources/*|*/src/main/resources/*|src/test/resources/*|*/src/test/resources/*) ;;
    config/*|prompts/*|docker/*) ;;
    docs/*|*.md) ;;
    *) continue ;;
  esac
  [[ -f "$f" ]] || continue
  if [[ ! -f "$marker" || "$f" -nt "$marker" ]]; then
    if is_docs_only "$f"; then
      docs_stale+=("$f")
    else
      stale+=("$f")
    fi
  fi
done < <(list_sources)

if (( ${#stale[@]} > 0 )); then
  if [[ "$stop_hook_active" == true ]]; then
    # The warning text is fixed ASCII without quotes or backslashes, plus a number, so it is
    # valid inside a JSON string without escaping.
    warning="WARNING from .claude/hooks/verify-tests-ran.sh: tests were not verified after the last code edit. ${#stale[@]} code file(s) changed after the last passing test run, and the test marker $marker is stale or missing. This stop is allowed only because the stop hook already blocked once (stop_hook_active). The step report must say that tests were not verified after the last code edit (TEST RESULTS and RISKS), and the code-reviewer and the human gate must record it. Work is not done until sbt check passes."
    printf '{"systemMessage": "%s"}\n' "$warning"
    {
      echo "$warning"
      echo "Changed files (first 10):"
      printf '  %s\n' "${stale[@]:0:10}"
    } >&2
    exit 0
  fi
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

# No stale code path: a fresh marker, or only docs-only paths changed. Allowed silently.
exit 0
