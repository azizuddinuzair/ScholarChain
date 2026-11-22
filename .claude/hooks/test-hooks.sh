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
# The verify-tests-ran.sh amendment 7 cases (docs/agents.md section 5, decision 24) run the hook
# against throwaway fixture directories created by mktemp outside the repository and removed on
# exit; they also check stdout and stderr (block message, systemMessage warning, or silence).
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
  label="${label//$'\n'/\\n}"; label="${label//$'\r'/\\r}"   # one output line per case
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
echo "-- amendment 7 (R03): DynamoDB deletion and protection-disabling forms"
g 2 "aws dynamodb delete-table --table-name t"
g 2 "aws dynamodb delete-backup --backup-arn arn:aws:dynamodb:us-east-1:111111111111:table/t/backup/b"
g 2 "aws dynamodb delete-item --table-name t --key '{\"id\":{\"S\":\"1\"}}'"
g 2 "aws dynamodb delete-global-table --global-table-name g"
g 2 "aws dynamodb update-table --table-name t --no-deletion-protection-enabled"
g 2 "aws dynamodb update-table --cli-input-json '{\"TableName\":\"t\",\"DeletionProtectionEnabled\":false}'"
g 2 "aws dynamodb update-table --table-name t --cli-input-json file://u.json"
g 2 "aws dynamodb update-table --table-name t --replica-updates '[{\"Delete\":{\"RegionName\":\"us-west-2\"}}]'"
g 2 "aws dynamodb update-continuous-backups --table-name t --point-in-time-recovery-specification PointInTimeRecoveryEnabled=false"
g 2 "aws dynamodb update-continuous-backups --table-name t --point-in-time-recovery-specification '{\"PointInTimeRecoveryEnabled\": false}'"
g 2 "aws dynamodb update-continuous-backups --table-name t --point-in-time-recovery-specification file://pitr.json"
g 2 "aws dynamodb batch-write-item --request-items '{\"t\":[{\"DeleteRequest\":{\"Key\":{\"id\":{\"S\":\"1\"}}}}]}'"
g 2 "aws dynamodb transact-write-items --transact-items '[{\"Delete\":{\"TableName\":\"t\",\"Key\":{\"id\":{\"S\":\"1\"}}}}]'"
g 2 "aws dynamodb transact-write-items --transact-items file://t.json"
g 2 "aws dynamodb execute-statement --statement \"DELETE FROM t WHERE id='1'\""
echo "-- amendment 7 (R03): S3 Vectors deletion forms"
g 2 "aws s3vectors delete-index --vector-bucket-name b --index-name i"
g 2 "aws s3vectors delete-vector-bucket --vector-bucket-name b"
g 2 "aws s3vectors delete-vectors --vector-bucket-name b --index-name i --keys k1"
g 2 "aws s3vectors delete-vector-bucket-policy --vector-bucket-name b"
echo "-- amendment 7 (R03): wrappers, prefixes, global options, continuations, newlines, chains, echo probes"
g 2 "bash -c 'aws dynamodb delete-table --table-name t'"
g 2 "sh -c \"aws s3vectors delete-vectors --vector-bucket-name b --index-name i --keys k\""
g 2 "bash -lc 'aws dynamodb update-table --table-name t --no-deletion-protection-enabled'"
g 2 "env AWS_PROFILE=ro aws dynamodb delete-item --table-name t --key k"
g 2 "env AWS_REGION=us-east-1 aws s3vectors delete-index --index-name i"
g 2 "AWS_REGION=us-east-1 aws dynamodb delete-backup --backup-arn a"
g 2 "AWS_PAGER= aws s3vectors delete-vector-bucket --vector-bucket-name b"
g 2 "aws --region us-east-1 dynamodb delete-table --table-name t"
g 2 "aws dynamodb --region us-east-1 delete-table --table-name t"
g 2 $'aws dynamodb update-table --table-name t \\\n  --no-deletion-protection-enabled'
g 2 $'aws dynamodb transact-write-items \\\n  --transact-items \'[{"Delete":{"TableName":"t"}}]\''
g 2 $'aws dynamodb update-continuous-backups --table-name t \\\n  --point-in-time-recovery-specification PointInTimeRecoveryEnabled=false'
g 2 $'ls\naws s3vectors delete-vector-bucket --vector-bucket-name b'
g 2 "true && aws dynamodb delete-table --table-name t"
g 2 "false || aws s3vectors delete-index --index-name i"
g 2 "ls; aws dynamodb batch-write-item --request-items file://d.json"
g 2 "echo 'aws dynamodb delete-table --table-name X'"
g 2 "echo 'aws s3vectors delete-index --index-name X'"
echo "-- amendment 7 (R03): read-only DynamoDB and S3 Vectors commands stay allowed"
g 0 "aws dynamodb describe-table --table-name t"
g 0 "aws dynamodb list-tables"
g 0 "aws dynamodb get-item --table-name t --key '{\"id\":{\"S\":\"1\"}}'"
g 0 "aws dynamodb query --table-name t --key-condition-expression 'pk = :v' --expression-attribute-values '{\":v\":{\"S\":\"a\"}}'"
g 0 "aws dynamodb scan --table-name t --max-items 5"
g 0 "aws dynamodb describe-continuous-backups --table-name t"
g 0 "aws s3vectors list-indexes --vector-bucket-name b"
g 0 "aws s3vectors list-vector-buckets"
g 0 "aws s3vectors query-vectors --vector-bucket-name b --index-name i --top-k 5 --query-vector '{\"float32\":[0.1,0.2]}'"
g 0 "aws s3vectors get-vectors --vector-bucket-name b --index-name i --keys k1"
g 0 "aws s3vectors get-index --vector-bucket-name b --index-name i"
g 0 "bash -c 'aws dynamodb describe-table --table-name t'"
g 0 "env AWS_PROFILE=ro aws s3vectors list-indexes --vector-bucket-name b"
echo "-- amendment 7: non-deleting writes are left to the permission prompt (aws always asks)"
g 0 "aws dynamodb update-continuous-backups --table-name t --point-in-time-recovery-specification PointInTimeRecoveryEnabled=true"
g 0 "aws dynamodb transact-write-items --transact-items '[{\"Put\":{\"TableName\":\"t\",\"Item\":{\"id\":{\"S\":\"1\"}}}}]'"
echo "-- amendment 7: course-required coverage verified (existing patterns, unchanged)"
g 2 "aws s3api delete-bucket --bucket b"
g 2 "aws neptune delete-db-instance --db-instance-identifier i"
g 2 "aws ecr delete-repository --repository-name r --force"
g 2 "aws kms disable-key --key-id k"
g 2 "aws emr terminate-job-flows --job-flow-ids j-1"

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
echo "-- amendment 5 (a): set( as a function call is not an environment dump"
g 2 "set"
g 2 "set | grep AWS"
g 2 "env"
g 2 "printenv"
g 2 "export -p"
g 2 "declare -p"
g 2 "declare -x"
g 2 "( set )"
g 2 "sh -c 'set'"
g 2 "bash -lc set"
g 2 'echo $(set)'
g 2 "(set)"
g 0 'python3 -c "print(sorted(set([3,1,3])))"'
g 0 "set -euo pipefail"
g 0 "set -x"
g 0 'echo "use set() in python"'
g 0 "bash -c 'set -e; true'"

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
echo "-- amendment 5 (b) withdrawn: key and keystore file reads stay blocked"
g 2 "cat server.key"
g 2 "cp ./certs/tls.key /tmp/x"
g 2 "openssl rsa -in a.key -check"
g 2 "less id.pem"
g 2 'cat "my cert.p12"'
g 2 "grep -r BEGIN keys/prod.key"
g 2 "base64 secrets/app.jks"
g 2 "cat *.key"
g 2 'echo $(cat a.key)'
g 2 "cat {a.key,b.key}"
g 2 "openssl x509 -in=tls.pem"
echo "-- amendment 5 ruling: strict secret-material pattern restored (suffixed, globbed, odd-character names)"
g 2 "cat server.key.bak"
g 2 "cat server.key~"
g 2 "cat server.key*"
g 2 "cat 'server (1).pem'"
g 2 "cat backup#1/server.key"
g 2 "cat .key"
echo "-- amendment 5 (c) withdrawn: .env reads stay blocked"
g 2 "cat .env"
g 2 "source .env"
g 2 ". ./.env"
g 2 "cp .env /tmp/x"
g 2 "grep KEY .env.local"
g 2 "cat config/.env.production"
g 2 "tail -f ../.env"
g 2 'env $(cat .env) sbt run'
g 2 'cat ".env"'
g 2 'grep KEY "/my dir/.env"'
g 2 'echo "cat .env" | sh'
g 2 'bash -c "cat .env"'
g 2 'printf "%s" "$(cat .env)"'
g 2 "git check-ignore --stdin < .env"
g 2 "git check-ignore -v .env && cat .env"
g 2 'echo "x" > .env; cat .env'
g 2 'echo "cat .env" | csh'
g 2 '`echo "cat .env"`'
g 2 '$(echo "cat .env")'
echo "-- accepted over-blocking (amendment 5 ruling): harmless commands that mention a key or .env name stay blocked"
g 2 "sbt 'show core/Compile/dependencyClasspath' # moduleID.key,"
g 2 'grep -n "entry.get(moduleID.key)" project/HadoopClasspathGuard.scala'
g 2 'grep -n "reads no .env-style files" modules/core/src/main/scala/scholarchain/core/config/ConfigLoader.scala'
g 2 "git check-ignore -v --no-index .env"
g 2 'echo "the .key field"'
g 2 'echo "never read .env files"'

echo "== guard-dangerous.sh: amendment 5 newline and carriage-return segmenting"
g 2 $'git check-ignore -q x\ncat .env'
g 2 $'set\n(true)'
g 2 $'ls\nenv'
g 2 $'ls\nprintenv'
g 2 $'true\nset'
g 2 $'echo hi\r\ncat .env'
g 2 $'true\ndeclare -p'
g 2 $'true\rset'
g 2 $'git push origin main \\\n--force'
echo "-- narrowing (a) still holds with newline segmenting"
g 0 'python3 -c "print(sorted(set([3,1,3])))"'
g 0 "set -euo pipefail"
g 0 "set -x"
g 0 $'set -e\nsbt check'
echo "-- repair 02 ruling 5 (C-R1): no backslash-newline continuation join; every line is its own command"
g 2 $'echo \\\\\nprintenv'
g 2 $'true #\\\nprintenv'
g 2 $'ls \\\nenv'
g 2 $'echo \\\r\nprintenv'
g 2 $'echo \\\\\nset'
g 2 $'true # \\\nset'
echo "-- repair 02 ruling 1: accepted over-block, a continued command is cut at the line break"
g 2 $'env FOO=1 \\\nsbt check'

echo "== guard-dangerous.sh: repair 02 ruling 7, environment-dump command word"
echo "-- KNOWN-GAP (accepted risk, docs/agents.md section 9): the env loop judges only the first word after a fixed prefix list"
echo "-- M-R1 inputs (code-reviewer, repair 01) and the ruling 2 must-block additions"
g 0 "if true; then printenv; fi"
g 0 "! printenv"
g 0 "eval set"
g 0 "while false; do :; done; until false; do env; done"
g 0 "2>/dev/null printenv"
g 0 "command -p printenv"
g 0 "nice -n 5 printenv"
g 0 "time -p env"
g 0 "set > /tmp/e"
g 0 "set 2>&1"
g 0 "env > /tmp/e"
g 0 "then printenv"
g 0 "timeout 5 printenv"
echo "-- further inputs of the same class (repair 02 step 1 extra cases, step 2 CR-1 and CR-2)"
g 0 "2>&1 printenv"
g 0 "&>/dev/null env"
g 0 "export > /tmp/e"
g 0 "sudo -u root printenv"
g 0 "timeout -s KILL 5 env"
g 0 "eval export -p"
g 0 "if ! printenv; then true; fi"
g 0 "bash -c 'nice -n 5 printenv'"
g 0 "stdbuf --output L printenv"
g 0 "bash -c 'stdbuf --output L printenv'"
g 0 "sudo --user root printenv"
g 0 'set > "/tmp/a b"'
g 0 'env > "/tmp/a b"'
g 0 'export > "/tmp/a b"'
g 0 '> "/tmp/a b" printenv'
g 0 'set > /tmp/a\ b'
g 0 'FOO="1" printenv'
g 0 'env FOO="1"'
echo "-- KNOWN-GAP, amendment 6: inputs found in the repair 02 review, queued in docs/agent-runs/phase-04/human-gate.md (Known gaps)"
g 0 "sudo -P printenv"
g 0 "printenv>/tmp/e"
g 0 "env printenv"
g 0 "bash -o posix -c printenv"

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

echo "== verify-tests-ran.sh: amendment 7 (decision 24) fixture cases"
# Each case runs the hook against a throwaway fixture directory created by mktemp outside the
# repository (not a git work tree, so the hook lists files with find). The repository and its
# real marker are never touched. File ages are set with touch -d.
fx_root="$(mktemp -d)"
trap 'rm -rf -- "$fx_root"' EXIT
old='2020-01-01 00:00:00'; mid='2021-01-01 00:00:00'; new='2022-01-01 00:00:00'

# fixture NAME MARKER(old|mid|new|none) [PATH...]: build.sbt and every listed PATH are created
# at $old; the marker is created at the given time; PATHs given as path@new are created at $new.
fixture() {
  local d="$fx_root/$1" when="$2" spec p t; shift 2
  mkdir -p "$d/.claude"
  printf 'x\n' > "$d/build.sbt"; touch -d "$old" "$d/build.sbt"
  for spec in "$@"; do
    p="${spec%@new}"; t="$old"; [[ "$spec" == *@new ]] && t="$new"
    mkdir -p "$d/$(dirname "$p")"; printf 'x\n' > "$d/$p"; touch -d "$t" "$d/$p"
  done
  case "$when" in
    none) ;;
    old) : > "$d/.claude/.last-test-run"; touch -d "$old" "$d/.claude/.last-test-run" ;;
    mid) : > "$d/.claude/.last-test-run"; touch -d "$mid" "$d/.claude/.last-test-run" ;;
    new) : > "$d/.claude/.last-test-run"; touch -d "$new" "$d/.claude/.last-test-run" ;;
  esac
  printf '%s' "$d"
}

# stop_case EXPECTED MODE LABEL DIR JSON. MODE: block = exit 2 and BLOCKED on stderr, no
# systemMessage; warn = exit 0, stdout is JSON whose systemMessage says tests were not
# verified, and stderr carries the same text; silent = exit 0 with empty stdout and stderr.
stop_case() {
  local expected="$1" mode="$2" label="$3" dir="$4" json="$5" rc=0 out err ok=1
  err="$fx_root/stderr.txt"
  out="$(CLAUDE_PROJECT_DIR="$dir" bash "$hooks/verify-tests-ran.sh" <<< "$json" 2>"$err")" || rc=$?
  [[ "$rc" == "$expected" ]] || ok=0
  case "$mode" in
    block) grep -q 'BLOCKED by .claude/hooks/verify-tests-ran.sh' "$err" || ok=0
           grep -q 'systemMessage' <<< "$out" && ok=0 ;;
    warn)  jq -e '.systemMessage | test("tests were not verified after the last code edit")' <<< "$out" >/dev/null 2>&1 || ok=0
           grep -q 'tests were not verified after the last code edit' "$err" || ok=0 ;;
    silent) [[ -z "$out" && ! -s "$err" ]] || ok=0 ;;
  esac
  if (( ok )); then
    pass_n=$((pass_n + 1)); printf 'PASS  [verify-tests-ran.sh exp=%s/%s got=%s] %s\n' "$expected" "$mode" "$rc" "$label"
  else
    fail_n=$((fail_n + 1)); printf 'FAIL  [verify-tests-ran.sh exp=%s/%s got=%s] %s\n' "$expected" "$mode" "$rc" "$label"
  fi
}
stop_json() { jq -nc --arg e "$1" --argjson a "$2" '{hook_event_name:$e,stop_hook_active:$a}'; }

code_scala="modules/x/src/main/scala/A.scala"
d="$(fixture a mid "$code_scala@new")"
stop_case 2 block "(a) code change, stale marker, stop_hook_active false -> blocked" "$d" "$(stop_json Stop false)"
stop_case 2 block "(a) same, SubagentStop from an implementation agent -> blocked" "$d" \
  "$(jq -nc '{hook_event_name:"SubagentStop",agent_type:"rag-engineer",stop_hook_active:false}')"
stop_case 2 block "(a) same, stop_hook_active missing -> blocked" "$d" '{"hook_event_name":"Stop"}'
stop_case 2 block "(a) same, stop_hook_active is the string \"true\" -> blocked (fail-closed)" "$d" '{"hook_event_name":"Stop","stop_hook_active":"true"}'
stop_case 0 warn "(b) code change, stale marker, stop_hook_active true -> allowed with warning" "$d" "$(stop_json Stop true)"
stop_case 0 warn "(b) same, SubagentStop with stop_hook_active true -> allowed with warning" "$d" \
  "$(jq -nc '{hook_event_name:"SubagentStop",agent_type:"rag-engineer",stop_hook_active:true}')"
d="$(fixture b none "$code_scala")"
stop_case 2 block "(a) missing marker, code exists, stop_hook_active false -> blocked" "$d" "$(stop_json Stop false)"
stop_case 0 warn "(b) missing marker, code exists, stop_hook_active true -> allowed with warning" "$d" "$(stop_json Stop true)"
# (c) and (c2) (repair 01, ruling R3): docs/** and *.md paths are detected and then classified,
# so (c) fails if the docs-only classification breaks (a docs path treated as code is blocked),
# and (c2) fails if docs-only handling exempts a change set that also contains code.
d="$(fixture c mid "$code_scala" "docs/notes.md@new" "README.md@new" "modules/x/README.md@new")"
stop_case 0 silent "(c) docs-only change, stale marker -> allowed, no warning" "$d" "$(stop_json Stop false)"
d="$(fixture c2 mid "docs/notes.md@new" "$code_scala@new")"
stop_case 2 block "(c2) mixed change (one docs file plus one code file), stale marker, stop_hook_active false -> blocked" "$d" "$(stop_json Stop false)"
echo "-- detection of prompts/** and docker/**; module README stays docs-only (repair 01, ruling R4)"
d="$(fixture r4a mid "prompts/runtime/x.md@new")"
stop_case 2 block "prompts/runtime/x.md change, stale marker -> blocked (prompts/** is code, including .md)" "$d" "$(stop_json Stop false)"
d="$(fixture r4b mid "docker/x@new")"
stop_case 2 block "docker/x change, stale marker -> blocked" "$d" "$(stop_json Stop false)"
d="$(fixture r4c mid "modules/x/README.md@new")"
stop_case 0 silent "modules/x/README.md change alone, stale marker -> allowed, no warning" "$d" "$(stop_json Stop false)"
d="$(fixture r4d mid "prompts/entity-resolution/adjudicate.txt@new")"
stop_case 2 block "prompts/entity-resolution/adjudicate.txt change, stale marker -> blocked" "$d" "$(stop_json Stop false)"
d="$(fixture d new "$code_scala" "docs/notes.md")"
stop_case 0 silent "(d) fresh marker -> allowed, no warning" "$d" "$(stop_json Stop false)"
d="$(fixture e mid "$code_scala@new")"
stop_case 2 block "(e) unparseable stdin, code change, stale marker -> blocked" "$d" 'not json {'
stop_case 2 block "(e) empty stdin, code change, stale marker -> blocked" "$d" ''
echo "-- docs-only classification cannot exempt a code path"
d="$(fixture f mid "$code_scala@new" "docs/notes.md@new")"
stop_case 2 block "docs change plus code change, stale marker -> blocked" "$d" "$(stop_json Stop false)"
d="$(fixture g mid "docs/tools/Gen.scala@new")"
stop_case 2 block "docs/tools/Gen.scala (Scala under docs/) -> blocked" "$d" "$(stop_json Stop false)"
d="$(fixture h mid "prompts/schemas/README.md@new")"
stop_case 2 block "prompts/schemas/README.md -> blocked" "$d" "$(stop_json Stop false)"
d="$(fixture i mid "config/scholarchain.conf@new")"
stop_case 2 block "config/scholarchain.conf -> blocked" "$d" "$(stop_json Stop false)"
d="$(fixture j mid "config/README.md@new")"
stop_case 2 block "config/README.md -> blocked" "$d" "$(stop_json Stop false)"
d="$(fixture k mid "project/NOTES.md@new")"
stop_case 2 block "project/NOTES.md -> blocked" "$d" "$(stop_json Stop false)"
d="$(fixture l mid "modules/x/src/main/resources/notes.md@new")"
stop_case 2 block "modules/x/src/main/resources/notes.md (.md under src/) -> blocked" "$d" "$(stop_json Stop false)"
d="$(fixture m mid "build.sbt.d/extra.sbt@new")"
stop_case 2 block "an .sbt file at an unlisted path -> blocked" "$d" "$(stop_json Stop false)"
echo "-- the hook never writes the marker"
d="$(fixture n mid "$code_scala@new")"
before="$(stat -c %Y "$d/.claude/.last-test-run")"
stop_case 0 warn "warn path leaves the marker unchanged (checked next)" "$d" "$(stop_json Stop true)"
after="$(stat -c %Y "$d/.claude/.last-test-run")"
if [[ "$before" == "$after" ]]; then
  pass_n=$((pass_n + 1)); echo "PASS  [verify-tests-ran.sh] marker mtime unchanged after the warn path ($before)"
else
  fail_n=$((fail_n + 1)); echo "FAIL  [verify-tests-ran.sh] marker mtime changed after the warn path ($before -> $after)"
fi

echo
echo "RESULT: $pass_n passed, $fail_n failed, $((pass_n + fail_n)) total"
[[ $fail_n -eq 0 ]]
