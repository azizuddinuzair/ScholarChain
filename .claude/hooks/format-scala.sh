#!/usr/bin/env bash
# format-scala.sh - PostToolUse hook for Write, Edit, and MultiEdit (constitutional, owned by
# factory-engineer).
#
# Formats the changed file only when it is a .scala file. Exits 0 without doing anything when
# no Scala file changed, when the file no longer exists, when .scalafmt.conf does not exist yet,
# or when neither scalafmt nor sbt is installed. A formatter failure is reported on stderr with
# exit 1 (non-blocking): the edit stands, and the agent is told to fix syntax and run sbt fmt.
set -euo pipefail

command -v jq >/dev/null 2>&1 || exit 0

input="$(cat)"
path="$(printf '%s' "$input" | jq -r '.tool_input.file_path // empty' 2>/dev/null || true)"
case "$path" in
  *.scala) ;;
  *) exit 0 ;;
esac
[[ -f "$path" ]] || exit 0

cwd="$(printf '%s' "$input" | jq -r '.cwd // empty' 2>/dev/null || true)"
root="${CLAUDE_PROJECT_DIR:-${cwd:-$PWD}}"
[[ -f "$root/.scalafmt.conf" ]] || exit 0

if command -v scalafmt >/dev/null 2>&1; then
  if ! scalafmt --quiet --config "$root/.scalafmt.conf" -- "$path" >/dev/null 2>&1; then
    echo "format-scala.sh: scalafmt could not format $path. Fix the syntax error, then run: sbt fmt" >&2
    exit 1
  fi
  exit 0
fi

if command -v sbt >/dev/null 2>&1 && [[ -f "$root/build.sbt" ]]; then
  if ! (cd "$root" && sbt -batch -no-colors "scalafmtOnly $path" >/dev/null 2>&1); then
    echo "format-scala.sh: sbt scalafmtOnly could not format $path. Fix the syntax error, then run: sbt fmt" >&2
    exit 1
  fi
  exit 0
fi

# No formatter installed: harmless no-op.
exit 0
