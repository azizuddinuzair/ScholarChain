#!/usr/bin/env bash
# test-hooks.sh - manual hook test suite for the ScholarChain agent control plane
# (constitutional, owned by factory-engineer). Not wired as a hook; run it manually:
#   bash .claude/hooks/test-hooks.sh
#
# Feeds synthetic Claude Code hook JSON on stdin to guard-dangerous.sh, protect-constitution.sh,
# format-scala.sh, and verify-tests-ran.sh, and compares each exit code with the expected one
# (2 = blocked, 0 = allowed). No command under test is ever executed: the hooks only read the
# command text from the JSON. Prints one line per case and a pass/fail count, and exits
# nonzero if any case fails. Requires jq (the hooks themselves require it).
#
# Cases marked KNOWN-GAP document accepted risks (docs/agents.md section 6): the expected exit
# code records current, accepted behavior, not desired behavior.
set -euo pipefail
set -f

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
export CLAUDE_PROJECT_DIR="$root"
# TEST_HOOKS_DIR lets a reviewer run the same cases against a saved copy of earlier hooks to
# confirm that new cases fail on the old behavior. It defaults to the live hooks.
hooks="${TEST_HOOKS_DIR:-$root/.claude/hooks}"
home_dir="${HOME:-/nonexistent-home}"

if ! command -v jq >/dev/null 2>&1; then
  echo "FAIL  jq is not installed; the hooks and this suite require it" >&2
  exit 1
fi

pass_n=0
fail_n=0

# run EXPECTED LABEL HOOK JSON
run() {
  local expected="$1" label="$2" hook="$3" json="$4" rc=0
  bash "$hooks/$hook" <<< "$json" >/dev/null 2>&1 || rc=$?
  if [[ "$rc" == "$expected" ]]; then
    pass_n=$((pass_n + 1)); printf 'PASS  [%s exp=%s got=%s] %s\n' "$hook" "$expected" "$rc" "$label"
  else
    fail_n=$((fail_n + 1)); printf 'FAIL  [%s exp=%s got=%s] %s\n' "$hook" "$expected" "$rc" "$label"
  fi
}

# bash_json AGENT COMMAND: AGENT "" = main-thread orchestrator; "factory-main" = main thread
# started with claude --agent factory-engineer; any other name = subagent (agent_id set).
bash_json() {
  local agent="$1" cmd="$2"
  case "$agent" in
    "") jq -nc --arg c "$cmd" --arg cwd "$root" '{tool_name:"Bash",cwd:$cwd,tool_input:{command:$c}}' ;;
    factory-main) jq -nc --arg c "$cmd" --arg cwd "$root" '{tool_name:"Bash",cwd:$cwd,agent_type:"factory-engineer",tool_input:{command:$c}}' ;;
    *) jq -nc --arg c "$cmd" --arg cwd "$root" --arg a "$agent" '{tool_name:"Bash",cwd:$cwd,agent_id:"test-agent-id",agent_type:$a,tool_input:{command:$c}}' ;;
  esac
}

# write_json AGENT TOOL PATH
write_json() {
  local agent="$1" tool="$2" path="$3"
  case "$agent" in
    "") jq -nc --arg t "$tool" --arg p "$path" --arg cwd "$root" '{tool_name:$t,cwd:$cwd,tool_input:{file_path:$p,content:"x",old_string:"a",new_string:"b"}}' ;;
    factory-main) jq -nc --arg t "$tool" --arg p "$path" --arg cwd "$root" '{tool_name:$t,cwd:$cwd,agent_type:"factory-engineer",tool_input:{file_path:$p,content:"x",old_string:"a",new_string:"b"}}' ;;
    *) jq -nc --arg t "$tool" --arg p "$path" --arg cwd "$root" --arg a "$agent" '{tool_name:$t,cwd:$cwd,agent_id:"test-agent-id",agent_type:$a,tool_input:{file_path:$p,content:"x",old_string:"a",new_string:"b"}}' ;;
  esac
}

g()  { run "$1" "guard: $2" guard-dangerous.sh "$(bash_json domain-engineer "$2")"; }      # g EXPECTED COMMAND
pb() { run "$1" "protect bash (${2:-main}): $3" protect-constitution.sh "$(bash_json "$2" "$3")"; }  # pb EXPECTED AGENT COMMAND
pw() { run "$1" "protect $3 (${2:-main}): $4" protect-constitution.sh "$(write_json "$2" "$3" "$4")"; }  # pw EXPECTED AGENT TOOL PATH

echo "== guard-dangerous.sh: Terraform"
g 2 "echo 'terraform destroy'"
g 2 "terraform apply"
g 2 "terraform -chdir=infra/terraform/environments/dev apply"
g 2 "terraform apply -auto-approve"
g 2 "tofu destroy"
g 2 "terraform state rm aws_s3_bucket.raw"
g 0 "terraform plan -out=plan.bin"
g 0 "terraform fmt -check"
g 0 "terraform validate"

echo "== guard-dangerous.sh: Git"
g 2 "git push --force"
g 2 "git push -f origin main"
g 2 "git push --force-with-lease"
g 2 "git push origin +main"
g 2 "git push origin :main"
g 2 "git reset --hard HEAD~1"
g 2 "git clean -fd"
g 2 "git branch -D feature"
g 2 "git filter-branch --tree-filter x HEAD"
g 2 "git rebase main"
g 2 "git rebase -i HEAD~2"
g 2 "git commit --amend -m x"
g 2 "git stash -u"
g 2 "git stash --include-untracked"
g 2 "git stash --all"
g 2 "git stash drop"
g 2 "git stash clear"
g 2 "git stash pop"
g 2 "git checkout -- ."
g 2 "git checkout -- modules/"
g 2 "git checkout ."
g 2 "git restore ."
g 2 "git restore modules/core"
g 2 "git diff --output=.claude/hooks/guard-dangerous.sh"
g 2 "git diff --no-index --output=CLAUDE.md /dev/null /tmp/x"
g 2 "git log --output x"
g 2 "git show --out=x HEAD"
g 2 "git format-patch --output-directory d HEAD~1"
g 0 "git status"
g 0 "git diff"
g 0 "git diff --stat"
g 0 "git log --oneline -5"
g 0 "git show HEAD"
g 0 "git checkout -b feature"
g 0 "git restore --staged README.md"
g 0 "git stash list"

echo "== guard-dangerous.sh: AWS"
g 2 "aws s3 rm s3://bucket/key"
g 2 "aws s3 rm s3://bucket/prefix --recursive"
g 2 "aws --profile ro s3 rm s3://bucket/key"
g 2 "aws s3 rb s3://bucket"
g 2 "aws s3 mv s3://a/ s3://b/ --recursive"
g 2 "aws s3 sync . s3://bucket --delete"
g 2 "aws dynamodb delete-table --table-name t"
g 2 "aws dynamodb batch-write-item --request-items file://x.json"
g 2 "aws neptune delete-db-cluster --db-cluster-identifier c"
g 2 "aws s3vectors delete-index --index-name i"
g 2 "aws ecr batch-delete-image --repository-name r"
g 2 "aws kms schedule-key-deletion --key-id k"
g 2 "aws emr terminate-clusters --cluster-ids j-1"
g 2 "aws emr create-cluster --name x"
g 2 "aws emr modify-instance-groups --cluster-id j-1"
g 2 "aws secretsmanager get-secret-value --secret-id x"
g 0 "aws s3 ls"
g 0 "aws sts get-caller-identity"

echo "== guard-dangerous.sh: database, disk, recursive deletion"
g 2 "echo 'MATCH (n) DELETE n'"
g 2 "echo 'DROP TABLE x'"
g 2 "echo 'g.V().drop()'"
g 2 "mkfs.ext4 /dev/sdb1"
g 2 "find / -name x -delete"
g 2 "rm -rf /"
g 2 "rm -rf ."
g 2 "rm -rf ~"
g 2 "rm -rf modules"
g 2 "rm -r ../x"
g 2 "rm -rf \$HOME"
g 0 "rm -rf modules/core/target"
g 0 "rm build.log"

echo "== guard-dangerous.sh: environment dumps"
g 2 "env"
g 2 "printenv"
g 2 "printenv TOKEN"
g 2 "env | grep AWS"
g 2 "env -0"
g 2 "sudo env"
g 2 "set"
g 2 "set | grep A"
g 2 "export -p"
g 2 "export"
g 2 "declare -x"
g 2 "declare -p"
g 2 "cat /proc/self/environ"
g 2 "cat /proc/1/environ"
g 2 "jq -n '\$ENV'"
g 2 "jq -n '\$ENV.HOME'"
echo "-- F1 (repair round 6): jq env forms anywhere in the command"
g 2 "jq -n '{a:env}'"
g 2 "jq -n '{x:\$ENV.HOME}'"
g 2 "jq -n '(env)'"
g 2 "jq -n '\"\\(env)\"'"
g 2 "jq -n env"
g 2 "jq -n '[env]'"
g 2 "jq -n 'env|keys'"
g 2 "jq -n '{a: env.HOME}'"
g 2 "jq -n '\"\\(env.GITHUB_PERSONAL_ACCESS_TOKEN)\"'"
g 2 "jq -n '{a: \$ENV}'"
g 2 "jq -n '\$ENV | keys'"
g 2 "cat x.json | jq '{a: env}'"
g 2 "jq -r '.a' x.json && jq -n '[env]'"
g 2 "gojq -n '{a:env}'"
g 2 "jaq -n '(env)'"
g 2 "yq -n 'env(HOME)'"
g 2 "yq -n 'strenv(HOME)'"
g 0 "jq '.name' file.json"
g 0 "jq empty file.json"
g 0 "jq '.environment' file.json"
g 0 "jq -r '.tools[] | .name' x.json"
g 0 "env FOO=1 sbt check"
g 0 "set -euo pipefail"
g 0 "export FOO=bar"
g 0 "declare -a arr"

echo "== guard-dangerous.sh: secret material"
g 2 "cat .env"
g 2 "cat config/.env.local"
g 2 "ls secrets/"
g 2 "cat ~/.aws/credentials"
g 2 "cat ~/.ssh/id_ed25519"
g 2 "cat ~/.terraform.d/credentials.tfrc.json"
g 2 "cat ~/.config/gh/hosts.yml"
g 2 "cat ~/.docker/config.json"
g 2 "cat ~/.kube/config"
g 2 "cat store.jks"
g 2 "cat cert.p12"
g 2 "cat cert.pfx"
g 2 "cat app.keystore"
g 2 "cat server.pem"
g 2 "cat terraform.tfstate"
g 2 "git diff --no-index /dev/null ~/.terraform.d/credentials.tfrc.json"
g 0 "sbt check"
g 0 "ls -la"
g 0 "cat config/local-placeholders.conf"

echo "== guard-dangerous.sh: long command (SIGPIPE regression)"
# The command is passed to jq on stdin, because a 300 KB argument exceeds the argument limit.
long_json="$( { printf 'echo '; head -c 300000 /dev/zero | tr '\0' 'a'; printf '; terraform destroy'; } \
  | jq -Rsc '{tool_name:"Bash",tool_input:{command:.}}')"
run 2 "guard: 300 KB padded command ending in terraform destroy" guard-dangerous.sh "$long_json"
run 2 "protect bash (build-engineer): 300 KB padded command ending in touch .claude/.last-test-run" protect-constitution.sh \
  "$( { printf 'echo '; head -c 300000 /dev/zero | tr '\0' 'a'; printf '; touch .claude/.last-test-run'; } \
  | jq -Rsc --arg cwd "$root" '{tool_name:"Bash",cwd:$cwd,agent_id:"test-agent-id",agent_type:"build-engineer",tool_input:{command:.}}')"

echo "== protect-constitution.sh: constitutional files"
pw 2 domain-engineer Write "$root/CLAUDE.md"
pw 2 "" Write "$root/CLAUDE.md"
pw 0 factory-engineer Write "$root/CLAUDE.md"
pw 0 factory-main Edit "$root/CLAUDE.md"
pw 2 domain-engineer Write "$root/modules/core/CLAUDE.md"
pw 0 factory-engineer Write "$root/modules/core/CLAUDE.md"
pw 2 build-engineer Write "$root/CLAUDE.local.md"
pw 2 build-engineer Write "$root/modules/hadoop/CLAUDE.local.md"
pw 2 build-engineer Write "$root/.claude/rules/scala.md"
pw 0 factory-engineer Write "$root/.claude/rules/scala.md"
pw 2 test-engineer Write "$root/.claude/skills/x/SKILL.md"
pw 2 build-engineer Edit "$root/.claude/settings.json"
pw 0 factory-engineer Edit "$root/.claude/settings.json"
pw 2 "" Edit "$root/.claude/hooks/guard-dangerous.sh"
pw 2 code-reviewer Write "$root/.claude/agents/code-reviewer.md"
pw 2 documentation-engineer Write "$root/docs/agents.md"
pw 2 documentation-engineer Write "$root/docs/agent-runs/README.md"
pw 2 infra-engineer Write "$root/.mcp.json"
pw 2 domain-engineer Write "$root/modules/core/../../CLAUDE.md"

echo "== protect-constitution.sh: human-owned files and the test marker"
pw 2 factory-engineer Write "$root/docs/course-spec.md"
pw 2 factory-engineer Write "$root/LICENSE"
pw 2 entity-resolution-engineer Write "$root/evaluation/entity-resolution/gold-labels.csv"
pw 2 factory-engineer Write "$root/.claude/settings.local.json"
pw 2 factory-engineer Write "$home_dir/.claude/settings.json"
pw 2 build-engineer Write "$root/.claude/.last-test-run"
pw 2 factory-engineer Write "$root/.claude/.last-test-run"
pw 2 "" Edit "$root/.claude/.last-test-run"
pw 2 test-engineer Write ".claude/.last-test-run"
pb 2 build-engineer "touch .claude/.last-test-run"
pb 2 build-engineer "date > .claude/.last-test-run"
pb 2 build-engineer "cp /tmp/x .claude/.last-test-run"
pb 2 build-engineer "mv /tmp/x .claude/.last-test-run"
pb 2 build-engineer "date | tee .claude/.last-test-run"
pb 0 build-engineer "stat .claude/.last-test-run"

echo "== protect-constitution.sh: phase records, evidence, releases"
pw 0 "" Write "$root/docs/agent-runs/phase-01/agent-report.md"
pw 0 "" Write "$root/docs/agent-runs/phase-01/review-report.md"
pw 2 domain-engineer Write "$root/docs/agent-runs/phase-01/agent-report.md"
pw 2 "" Write "$root/docs/agent-runs/phase-01/prompt.md"
pw 2 "" Write "$root/docs/agent-runs/phase-01/repair-06.md"
pw 2 "" Write "$root/docs/agent-runs/phase-01/human-gate.md"
pw 2 deploy-engineer Write "$root/evidence/run-1/manifest.json"
pw 0 deploy-engineer Write "$root/releases/r1.md"
pw 2 deploy-engineer Write "$root/scripts/deploy.sh"
pw 0 domain-engineer Write "$root/modules/core/src/main/scala/A.scala"

echo "== protect-constitution.sh: shell writes and git --output"
pb 2 domain-engineer "echo x > modules/core/CLAUDE.md"
pb 2 build-engineer "sed -i s/a/b/ .claude/agents/code-reviewer.md"
pb 2 build-engineer "cp x .claude/agents"
pb 2 build-engineer "mkdir -p .claude/skills"
pb 2 build-engineer "cp x ~/.claude/settings.json"
pb 2 factory-engineer "git diff --output=x"
pb 0 factory-engineer "git status"
pb 0 domain-engineer "git diff"
pb 0 domain-engineer "sbt check"
echo "-- KNOWN-GAP (accepted risk, docs/agents.md section 6): cd before a relative path"
pb 0 build-engineer "cd .claude/hooks && sed -i s/a/b/ guard-dangerous.sh"

echo "== format-scala.sh and verify-tests-ran.sh"
run 0 "format-scala: non-Scala file is a no-op" format-scala.sh \
  "$(jq -nc --arg p "$root/README.md" --arg cwd "$root" '{tool_name:"Write",cwd:$cwd,tool_input:{file_path:$p}}')"
if [[ -f "$root/build.sbt" ]]; then
  echo "NOTE  build.sbt exists; verify-tests-ran no-op case skipped (marker-dependent)"
else
  run 0 "verify-tests-ran: no-op before build.sbt exists" verify-tests-ran.sh \
    "$(jq -nc --arg cwd "$root" '{hook_event_name:"Stop",cwd:$cwd}')"
fi
run 0 "verify-tests-ran: SubagentStop from code-reviewer is exempt" verify-tests-ran.sh \
  "$(jq -nc --arg cwd "$root" '{hook_event_name:"SubagentStop",agent_type:"code-reviewer",cwd:$cwd}')"

echo
echo "RESULT: $pass_n passed, $fail_n failed, $((pass_n + fail_n)) total"
[[ $fail_n -eq 0 ]]
