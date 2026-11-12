#!/usr/bin/env bash
# validate-agent-files.sh - manual validation script for the ScholarChain agent control plane
# (constitutional, owned by factory-engineer). Not wired as a hook; run it manually:
#   bash .claude/hooks/validate-agent-files.sh
#
# Checks: agent frontmatter (name matches filename, description present, tools explicit and
# without wildcards), required agent set, unique names, model fields, report contract,
# reviewer and operator tool fences (the operator deploy-engineer may hold Write only, scoped
# to releases/** in its role file), catalog tools in docs/agents.md matching frontmatter,
# unique section 3 ownership rows, hook shebang/strict mode/executable bit/bash -n,
# hook wiring in settings.json, JSON syntax of settings.json and .mcp.json, MCP secrets as
# environment references only, required commands and their named agents, and that every agent
# is referenced in docs/agents.md. Exits nonzero on any failure. The manual hook test suite
# .claude/hooks/test-hooks.sh is checked like a hook (shebang, strict mode, executable bit,
# bash -n) but is exempt from the wiring check, like this script.
set -euo pipefail

root="${CLAUDE_PROJECT_DIR:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
cd "$root"

fail=0
pass() { printf 'PASS  %s\n' "$1"; }
bad()  { printf 'FAIL  %s\n' "$1"; fail=1; }

required_agents=(factory-engineer build-engineer domain-engineer dataset-engineer hadoop-engineer
  entity-resolution-engineer spark-engineer storage-engineer rag-engineer service-engineer
  test-engineer code-reviewer infra-engineer deploy-engineer experiment-engineer
  documentation-engineer incident-responder dependency-updater)
reviewer_agents=(code-reviewer)
operator_agents=(deploy-engineer)
# Ratified operator write grant (docs/agents.md section 5, decision 5): Write only, releases/** only.
operator_write_ok='^Write$'
sonnet_agents=(documentation-engineer dependency-updater)
known_tools='^(Read|Grep|Glob|Write|Edit|MultiEdit|NotebookEdit|Bash|WebFetch|WebSearch|TodoWrite|mcp__[A-Za-z0-9_-]+__[A-Za-z0-9_-]+)$'
write_tools='^(Write|Edit|MultiEdit|NotebookEdit)$'
contract_fields=("STATUS:" "OWNER:" "WORK ORDER:" "FILES CREATED:" "FILES MODIFIED:" "COMMANDS RUN:"
  "TEST RESULTS:" "VALIDATION RESULTS:" "ASSUMPTIONS:" "RISKS:" "MANUAL ACTION REQUIRED:"
  "BLOCKED-ON OWNER:" "BLOCKED-ON EVIDENCE:" "NEXT GATE:")

in_list() { local x="$1"; shift; local e; for e in "$@"; do [[ "$e" == "$x" ]] && return 0; done; return 1; }

# frontmatter FIELD FILE -> value of a top-level key inside the first --- ... --- block
frontmatter() {
  awk -v key="$2" 'NR==1 && $0!="---" {exit} NR==1 {next} $0=="---" {exit}
    index($0, key":")==1 { sub("^" key ":[ ]*", ""); print; exit }' "$1"
}

json_ok() {
  if command -v jq >/dev/null 2>&1; then jq empty "$1" >/dev/null 2>&1
  else python3 -c 'import json,sys; json.load(open(sys.argv[1]))' "$1" >/dev/null 2>&1; fi
}

echo "== Agent files"
declare -A seen_names=()
shopt -s nullglob
agent_files=(.claude/agents/*.md)
[[ ${#agent_files[@]} -gt 0 ]] || bad "no agent files under .claude/agents/"
for f in "${agent_files[@]}"; do
  base="$(basename "$f" .md)"
  name="$(frontmatter "$f" name)"
  desc="$(frontmatter "$f" description)"
  tools="$(frontmatter "$f" tools)"
  model="$(frontmatter "$f" model)"
  [[ "$name" == "$base" ]] && pass "$f name matches filename ($name)" || bad "$f name '$name' does not match filename '$base'"
  [[ -n "$desc" ]] && pass "$f description present" || bad "$f description missing"
  if [[ -z "$tools" ]]; then
    bad "$f tools field missing or empty (omission inherits all tools)"
  else
    tool_ok=1
    IFS=',' read -r -a tl <<< "$tools"
    for t in "${tl[@]}"; do
      t="$(echo "$t" | xargs)"
      if [[ "$t" == *'*'* ]]; then bad "$f wildcard tool grant '$t'"; tool_ok=0
      elif ! [[ "$t" =~ $known_tools ]]; then bad "$f unknown tool '$t'"; tool_ok=0; fi
      if in_list "$base" "${reviewer_agents[@]}" && { [[ "$t" =~ $write_tools ]] || [[ "$t" == "Bash" ]]; }; then
        bad "$f reviewer-class agent holds write-capable tool '$t'"; tool_ok=0
      fi
      if in_list "$base" "${operator_agents[@]}" && [[ "$t" =~ $write_tools ]] && ! [[ "$t" =~ $operator_write_ok ]]; then
        bad "$f operator agent holds authoring tool '$t'"; tool_ok=0
      fi
      if in_list "$base" "${operator_agents[@]}" && [[ "$t" =~ $operator_write_ok ]] && ! grep -qF 'releases/**' "$f"; then
        bad "$f operator agent holds Write without a releases/** scope in its role file"; tool_ok=0
      fi
      if [[ "$base" == "dependency-updater" && "$t" =~ ^(Write|MultiEdit|NotebookEdit)$ ]]; then
        bad "$f dependency-updater may only Edit project/Versions.scala, not '$t'"; tool_ok=0
      fi
    done
    [[ $tool_ok -eq 1 ]] && pass "$f tools explicit and fenced ($tools)"
  fi
  if in_list "$base" "${sonnet_agents[@]}"; then
    [[ "$model" == "sonnet" ]] && pass "$f model: sonnet" || bad "$f must set model: sonnet"
  else
    [[ -z "$model" ]] && pass "$f model inherited" || bad "$f must omit model (found '$model')"
  fi
  missing=""
  for c in "${contract_fields[@]}"; do grep -qF "$c" "$f" || missing+=" $c"; done
  [[ -z "$missing" ]] && pass "$f report contract complete" || bad "$f report contract missing:$missing"
  if [[ -n "$name" ]]; then
    if [[ -n "${seen_names[$name]:-}" ]]; then bad "duplicate agent name '$name' in $f and ${seen_names[$name]}"
    else seen_names[$name]="$f"; fi
  fi
done
for a in "${required_agents[@]}"; do
  [[ -f ".claude/agents/$a.md" ]] && pass "required agent present: $a" || bad "required agent missing: $a"
done
for f in "${agent_files[@]}"; do
  base="$(basename "$f" .md)"
  in_list "$base" "${required_agents[@]}" || bad "agent $base is not in the ratified required set (orphan)"
done
pass "agent name uniqueness checked (${#seen_names[@]} unique names)"

echo "== Ownership map references"
if [[ -f docs/agents.md ]]; then
  for a in "${required_agents[@]}"; do
    grep -qF "\`$a\`" docs/agents.md && pass "docs/agents.md references $a" || bad "docs/agents.md does not reference $a"
  done
else
  bad "docs/agents.md missing"
fi
if [[ -f docs/agents.md ]]; then
  for a in "${required_agents[@]}"; do
    row="$(grep -E "^\| \`$a\` \|" docs/agents.md | head -n1 || true)"
    cat_tools="$(printf '%s' "$row" | awk -F'|' '{print $4}' | sed -e 's/(.*)//' | xargs || true)"
    fm_tools="$(frontmatter ".claude/agents/$a.md" tools 2>/dev/null | xargs || true)"
    [[ -n "$cat_tools" && "$cat_tools" == "$fm_tools" ]] && pass "catalog tools match frontmatter for $a ($fm_tools)" || bad "catalog tools '$cat_tools' differ from frontmatter '$fm_tools' for $a"
  done
  dup_rows="$(awk '/^## 3\./{s=1;next} /^## /{s=0} s && /^\| /' docs/agents.md | awk -F'|' 'NR>2{gsub(/^ +| +$/,"",$2); print $2}' | sort | uniq -d)"
  [[ -z "$dup_rows" ]] && pass "docs/agents.md section 3 has no duplicate path rows" || bad "docs/agents.md section 3 duplicate path rows: $dup_rows"
fi
[[ -f CLAUDE.md ]] && grep -qF '@docs/agents.md' CLAUDE.md && pass "CLAUDE.md imports docs/agents.md" || bad "CLAUDE.md missing or does not import @docs/agents.md"

echo "== JSON syntax"
for j in .claude/settings.json .mcp.json; do
  if [[ -f "$j" ]] && json_ok "$j"; then pass "$j parses as JSON"; else bad "$j missing or invalid JSON"; fi
done

echo "== MCP secret references"
if [[ -f .mcp.json ]] && command -v jq >/dev/null 2>&1 && json_ok .mcp.json; then
  leaks="$(jq -r '.mcpServers // {} | to_entries[] | .key as $s | (.value.env // {}) | to_entries[]
      | select(.key | test("TOKEN|SECRET|PASSWORD|KEY|CREDENTIAL"; "i"))
      | select(.value | test("^\\$\\{[A-Za-z_][A-Za-z0-9_]*(:-)?\\}$") | not)
      | "\($s).\(.key)"' .mcp.json)"
  [[ -z "$leaks" ]] && pass ".mcp.json secret-like env values are \${VAR} references only" || bad ".mcp.json literal secret-like values: $leaks"
fi

echo "== Hooks"
hook_files=(.claude/hooks/*.sh)
[[ ${#hook_files[@]} -gt 0 ]] || bad "no hook scripts under .claude/hooks/"
for h in "${hook_files[@]}"; do
  [[ "$(head -n1 "$h")" == "#!/usr/bin/env bash" ]] && pass "$h shebang" || bad "$h shebang is not #!/usr/bin/env bash"
  grep -qx 'set -euo pipefail' "$h" && pass "$h set -euo pipefail" || bad "$h lacks set -euo pipefail"
  [[ -x "$h" ]] && pass "$h executable" || bad "$h is not executable (chmod +x $h)"
  if bash -n "$h" 2>/dev/null; then pass "$h bash -n"; else bad "$h fails bash -n"; fi
done

echo "== Hook wiring"
if [[ -f .claude/settings.json ]] && command -v jq >/dev/null 2>&1 && json_ok .claude/settings.json; then
  wired="$(jq -r '.hooks // {} | .[] | .[] | .hooks[]? | .command' .claude/settings.json | grep -oE '\.claude/hooks/[A-Za-z0-9_.-]+' | sort -u || true)"
  for w in $wired; do
    [[ -x "$w" ]] && pass "settings.json hook exists and is executable: $w" || bad "settings.json references missing or non-executable hook: $w"
  done
  for h in "${hook_files[@]}"; do
    # Manual scripts, not hooks: this validator and the hook test suite are never wired.
    case "$(basename "$h")" in validate-agent-files.sh|test-hooks.sh) continue ;; esac
    grep -qxF "$h" <<< "$wired" && pass "hook wired in settings.json: $h" || bad "hook not wired in settings.json (orphan): $h"
  done
  for ev in PreToolUse PostToolUse Stop SubagentStop; do
    jq -e --arg ev "$ev" '.hooks[$ev] | length > 0' .claude/settings.json >/dev/null 2>&1 && pass "settings.json has $ev hooks" || bad "settings.json lacks $ev hooks"
  done
fi

echo "== Commands"
for c in deploy rollback incident run-pipeline experiment; do
  cf=".claude/commands/$c.md"
  if [[ ! -f "$cf" ]]; then bad "command missing: $cf"; continue; fi
  named=0
  for a in "${required_agents[@]}"; do grep -qF "\`$a\`" "$cf" && named=1; done
  [[ $named -eq 1 ]] && pass "$cf names a responsible agent" || bad "$cf names no existing agent"
  for ref in $(grep -oE 'scripts/[A-Za-z0-9_.-]+\.sh' "$cf" | sort -u); do
    [[ -f "$ref" ]] && pass "$cf script exists: $ref" || printf 'NOTE  %s references %s, which does not exist yet (owner: infra-engineer)\n' "$cf" "$ref"
  done
done

echo
if [[ $fail -eq 0 ]]; then echo "RESULT: PASS"; else echo "RESULT: FAIL"; fi
exit $fail
