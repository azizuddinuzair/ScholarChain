#!/usr/bin/env bash
# protect-constitution.sh - PreToolUse hook for Write, Edit, MultiEdit, NotebookEdit, and Bash
# (constitutional, owned by factory-engineer).
#
# Policy:
#   1. Constitutional files may be written only when the hook input identifies the caller as
#      factory-engineer (agent_type == "factory-engineer"). Constitutional files:
#        CLAUDE.md and CLAUDE.local.md at any depth, docs/agents.md, docs/agent-runs/README.md,
#        .claude/settings.json, .mcp.json, .claude/agents/**, .claude/hooks/**,
#        .claude/commands/**, .claude/rules/**, .claude/skills/**
#   2. Human-owned files are never written by any agent: docs/course-spec.md, LICENSE,
#      evaluation/entity-resolution/gold-labels.csv, .claude/settings.local.json, and the
#      user-level Claude Code directory ~/.claude/** (outside the repository).
#   2a. The test marker .claude/.last-test-run is never written by any agent tool call; only
#      the sbt markTestRun task (inside the sbt process, invisible to hooks) writes it.
#   2b. Any git command with --output (any form, including abbreviations such as --out=) is a
#      file-writing command and is blocked for every agent.
#   3. Phase records: the main-thread orchestrator (no agent_id and no agent_type) may write
#      only docs/agent-runs/phase-NN/{agent-report.md,review-report.md,test-report.md}.
#      Subagents and named agents never write under docs/agent-runs/phase-*/. Every other
#      file there (prompt.md, human-gate.md, commit.txt, repair-NN.md, anything else) is
#      human-owned and blocked for every agent.
#   4. evidence/** is written only by running scripts/archive-evidence.sh; file-writing tools
#      and shell writes that name evidence/ are blocked for every agent.
#   5. deploy-engineer may use file-writing tools only under releases/**.
#
# Identity mechanism and its limits (see docs/agents.md section 9):
#   Claude Code hook input carries agent_id (present only inside a subagent) and agent_type
#   (the subagent's configured name; also set on the main thread of a session started with
#   `claude --agent <name>`). These are names, not cryptographic identities. The main
#   orchestrator thread has no agent_type and is therefore treated as "not factory-engineer".
#   If a future client stops sending agent_type, this hook fails closed: nobody can write
#   constitutional files through Claude Code until the hook is repaired.
#   Bash coverage is heuristic (accepted RISK, docs/agents.md section 6): it catches common
#   write forms (redirection, tee, sed -i, cp, mv, rm, chmod, touch, rsync, tar, patch,
#   scripting interpreters, git --output) that name a protected path in the command text. It
#   is bypassed by indirection: cd before a relative path, globs, variables, symlinks, tools
#   it does not list, and writes performed inside a script or by sbt. The permission prompt
#   and human review are the second layer. A deleted, emptied, or crashing hook fails open;
#   bash .claude/hooks/validate-agent-files.sh and the post-restart probes detect it.
set -euo pipefail
set -f

if ! command -v jq >/dev/null 2>&1; then
  echo "BLOCKED by protect-constitution.sh: jq is not installed, so the write cannot be checked. Why: the safety floor fails closed. Approved alternative: install jq and retry." >&2
  exit 2
fi

input="$(cat)"
tool_name="$(jq -r '.tool_name // empty' 2>/dev/null <<< "$input" || true)"
agent_id="$(jq -r '.agent_id // empty' 2>/dev/null <<< "$input" || true)"
agent_type="$(jq -r '.agent_type // empty' 2>/dev/null <<< "$input" || true)"
cwd="$(jq -r '.cwd // empty' 2>/dev/null <<< "$input" || true)"
root="${CLAUDE_PROJECT_DIR:-${cwd:-$PWD}}"
root="$(realpath -m -- "$root")"
caller="${agent_type:-main-thread orchestrator}"
home_dir="$(realpath -m -- "${HOME:-/nonexistent-home}")"

# m TEXT REGEX: extended-regex match through a here-string (no SIGPIPE under pipefail).
m() { grep -Eq -- "$2" <<< "$1"; }

block() {
  {
    echo "BLOCKED by .claude/hooks/protect-constitution.sh"
    echo "What: $1"
    echo "Why: $2"
    echo "Approved alternative: $3"
  } >&2
  exit 2
}

# classify REL_PATH -> constitutional | human | marker | records | human_records | script_only | other
classify() {
  local p="$1"
  case "$p" in
    "$home_dir/.claude"|"$home_dir/.claude/"*) echo human ;;
    .claude/.last-test-run) echo marker ;;
    CLAUDE.md|*/CLAUDE.md|CLAUDE.local.md|*/CLAUDE.local.md) echo constitutional ;;
    docs/agents.md|docs/agent-runs/README.md|.claude/settings.json|.mcp.json) echo constitutional ;;
    .claude/agents|.claude/agents/*|.claude/hooks|.claude/hooks/*|.claude/commands|.claude/commands/*) echo constitutional ;;
    .claude/rules|.claude/rules/*|.claude/skills|.claude/skills/*) echo constitutional ;;
    docs/course-spec.md|LICENSE|evaluation/entity-resolution/gold-labels.csv|.claude/settings.local.json) echo human ;;
    docs/agent-runs/phase-[0-9][0-9]/agent-report.md|docs/agent-runs/phase-[0-9][0-9]/review-report.md|docs/agent-runs/phase-[0-9][0-9]/test-report.md) echo records ;;
    docs/agent-runs/*) echo human_records ;;
    evidence|evidence/*) echo script_only ;;
    *) echo other ;;
  esac
}

decide() {
  # $1 class, $2 path description
  case "$1" in
    constitutional)
      if [[ "$agent_type" != "factory-engineer" ]]; then
        block "write to constitutional file $2 by $caller" \
          "Constitutional files are owned by factory-engineer and change only through a human-ratified constitutional diff followed by a session restart." \
          "Return BLOCKED-ON factory-engineer with the requested change as evidence; the orchestrator routes it to factory-engineer, and the human ratifies it."
      fi ;;
    human)
      block "write to human-owned file $2 by $caller" \
        "docs/course-spec.md, LICENSE, evaluation/entity-resolution/gold-labels.csv, .claude/settings.local.json, and the user-level ~/.claude/** are human-owned; no agent writes them." \
        "Report the needed change as BLOCKED-ON human; the human edits the file outside Claude Code."
      ;;
    marker)
      block "write to the test marker $2 by $caller" \
        "Only the sbt markTestRun task, at the end of a passing sbt check, creates or updates .claude/.last-test-run; a hand-written marker would defeat the test-stop gate." \
        "Run sbt check. If tests cannot pass, report STATUS: FAILED or BLOCKED-ON with the owner."
      ;;
    records)
      if [[ -n "$agent_id" || -n "$agent_type" ]]; then
        block "write to phase record $2 by $caller" \
          "Only the main-thread orchestrator may write agent-report.md, review-report.md, and test-report.md under docs/agent-runs/phase-NN/; subagents never write phase records." \
          "Return your final report; the orchestrator archives it there with the human."
      fi ;;
    human_records)
      block "write to human-owned phase record $2 by $caller" \
        "Under docs/agent-runs/ only README.md (factory-engineer) and phase-NN/{agent,review,test}-report.md (orchestrator) are agent-writable; prompt.md, human-gate.md, commit.txt, repair-NN.md, and all other files are human-owned." \
        "Present the content to the human, who records it outside Claude Code."
      ;;
    script_only)
      block "direct write to evidence path $2 by $caller" \
        "evidence/** is owned by deploy-engineer and written only by running the approved scripts/archive-evidence.sh." \
        "Run the approved scripts/archive-evidence.sh under a human-approved work order, or return BLOCKED-ON infra-engineer if the script is missing."
      ;;
  esac
}

relpath() {
  local p="$1"
  [[ "$p" != /* ]] && p="${cwd:-$root}/$p"
  p="$(realpath -m -- "$p")"
  if [[ "$p" == "$root" ]]; then echo "."; return; fi
  if [[ "$p" == "$root/"* ]]; then echo "${p#"$root/"}"; else echo "$p"; fi
}

case "$tool_name" in
  Write|Edit|MultiEdit|NotebookEdit)
    path="$(jq -r '.tool_input.file_path // .tool_input.notebook_path // empty' 2>/dev/null <<< "$input" || true)"
    [[ -z "$path" ]] && exit 0
    rel="$(relpath "$path")"
    decide "$(classify "$rel")" "$rel"
    if [[ "$agent_type" == "deploy-engineer" && "$rel" != releases/* ]]; then
      block "file write to $rel by deploy-engineer" \
        "deploy-engineer's Write grant is limited to release records under releases/**; it authors nothing else." \
        "Return BLOCKED-ON with the owner of $rel from docs/agents.md section 3."
    fi
    ;;
  Bash)
    cmd="$(jq -r '.tool_input.command // empty' 2>/dev/null <<< "$input" || true)"
    [[ -z "$cmd" ]] && exit 0
    # Absolute references to the project root become relative.
    cmd_rel="${cmd//"$root/"/}"
    # A protected directory matches with or without a trailing slash.
    dir_end='([/[:space:]"'"'"';|&)]|$)'
    prot_c='(CLAUDE(\.local)?\.md|docs/agents\.md|docs/agent-runs/README\.md|\.claude/(agents|hooks|commands|rules|skills)'"$dir_end"'|\.claude/settings\.json|\.mcp\.json)'
    prot_h='(docs/course-spec\.md|LICENSE|evaluation/entity-resolution/gold-labels\.csv|\.claude/settings\.local\.json|(~|\$HOME|\$\{HOME\}|/home/[^/[:space:]]+|/root)/\.claude'"$dir_end"')'
    prot_m='\.claude/\.last-test-run'
    prot_r='docs/agent-runs/phase-[^[:space:]"'"'"';|&>)]*'
    prot_e='(^|[[:space:]=:>"'"'"'])(\./)?evidence/'
    writer='(^|[[:space:];&|(/])(tee|sed[[:space:]]+(-[a-zA-Z]*[[:space:]]+)*-i|sed[[:space:]]+--in-place|perl|mv|cp|rm|rmdir|unlink|mkdir|truncate|ln|install|dd|chmod|chown|touch|rsync|patch|tar|unzip|awk|gawk|sponge|ed|ex|vi|vim|nano|python3?|node|ruby|git[[:space:]]+(checkout|restore|apply|am|mv|rm|stash|reset|clean))([[:space:]]|$)'
    # check_records TEXT: classify every phase-record path named in TEXT.
    check_records() {
      local r
      while IFS= read -r r; do
        [[ -z "$r" ]] && continue
        decide "$(classify "$r")" "$r"
      done < <(grep -oE -- "$prot_r" <<< "$1" || true)
    }
    segs="$(printf '%s' "$cmd_rel" | sed -e 's/&&/\n/g' -e 's/||/\n/g' -e 's/[;|]/\n/g')"
    while IFS= read -r seg; do
      [[ -z "${seg// }" ]] && continue
      # (0) git --output in any form writes a file (review finding C1): blocked for every agent.
      if m "$seg" '(^|[[:space:];&|(/])git([[:space:]]|$)' \
          && m "$seg" '(^|[[:space:]])--[oO][uU]($|[^rR])|(^|[[:space:]])--[oO][uU][tT][pP][uU][tT]'; then
        block "git command with --output by $caller" \
          "git --output=FILE writes or overwrites an arbitrary file (including hooks and constitutional files) from an allow-listed read-only git command, so it is treated as a file-writing command and blocked." \
          "Use plain read-only git status, git diff, git log, or git show and read the output from the tool result."
      fi
      # (a) redirection whose target is a protected path
      targets="$(grep -oE -- '>>?[[:space:]]*["'"'"']?[^[:space:]&;|"'"'"']+' <<< "$seg" || true)"
      if [[ -n "$targets" ]]; then
        if m "$targets" "$prot_h"; then decide human "(shell redirection target)"; fi
        if m "$targets" "$prot_m"; then decide marker "(shell redirection target)"; fi
        if m "$targets" "$prot_c"; then decide constitutional "(shell redirection target)"; fi
        if m "$targets" "$prot_e"; then decide script_only "(shell redirection target)"; fi
        check_records "$targets"
      fi
      # (b) a file-modifying command that names a protected path
      if m "$seg" "$writer"; then
        if m "$seg" "$prot_h"; then decide human "(named in a file-modifying shell command)"; fi
        if m "$seg" "$prot_m"; then decide marker "(named in a file-modifying shell command)"; fi
        if m "$seg" "$prot_c"; then decide constitutional "(named in a file-modifying shell command)"; fi
        if m "$seg" "$prot_e"; then decide script_only "(named in a file-modifying shell command)"; fi
        check_records "$seg"
      fi
    done <<< "$segs"
    ;;
  *) ;;
esac

exit 0
