#!/usr/bin/env bash
# guard-dangerous.sh - PreToolUse hook for the Bash tool (constitutional, owned by factory-engineer).
#
# Reads the Claude Code hook JSON from stdin, extracts tool_input.command, and blocks
# destructive, history-changing, environment-dumping, or secret-reading commands by exiting 2
# with an actionable reason on stderr. Patterns match anywhere in the command string,
# including inside echo arguments and quotes, so a probe such as: echo 'terraform destroy'
# is blocked without being executed.
#
# Known limits (accepted RISK, docs/agents.md section 6 and section 9): this is a heuristic
# string matcher, not a sandbox. Obfuscated commands (string splicing, base64, variables
# expanded at run time, cd before a relative path, globs, symlinks, interpreters such as
# python -c, tools not listed here) and commands executed inside scripts or by sbt are not
# visible to this hook. The permission rules in .claude/settings.json and the human
# permission prompt are the second, independent layer. A deleted, emptied, or crashing hook
# fails open; bash .claude/hooks/validate-agent-files.sh and the post-restart probes detect it.
set -euo pipefail
set -f   # no pathname expansion: command words such as * must be inspected literally

if ! command -v jq >/dev/null 2>&1; then
  echo "BLOCKED by guard-dangerous.sh: jq is not installed, so the command cannot be inspected. Why: the safety floor fails closed. Approved alternative: install jq (sudo apt-get install jq) and retry." >&2
  exit 2
fi

input="$(cat)"
tool_name="$(jq -r '.tool_name // empty' 2>/dev/null <<< "$input" || true)"
if [[ -n "$tool_name" && "$tool_name" != "Bash" ]]; then
  exit 0
fi
cmd="$(jq -r '.tool_input.command // empty' 2>/dev/null <<< "$input" || true)"
if [[ -z "$cmd" ]]; then
  exit 0
fi

block() {
  # $1 what was blocked, $2 why, $3 approved alternative
  {
    echo "BLOCKED by .claude/hooks/guard-dangerous.sh"
    echo "What: $1"
    echo "Why: $2"
    echo "Approved alternative: $3"
  } >&2
  exit 2
}

# m TEXT REGEX: extended-regex match. Here-strings are used instead of printf | grep -q so
# that a long command cannot turn a match into a SIGPIPE (exit 141) under pipefail.
m() { grep -Eq -- "$2" <<< "$1"; }

# Normalize: lowercase, quotes and backslashes and backticks become spaces, whitespace collapsed.
norm="$(printf '%s' "$cmd" | tr '[:upper:]' '[:lower:]' | tr "\"'\\\\\`" '     ' | tr '\t\r\n' '   ' | tr -s ' ')"
# Segments: split on command separators so flags are judged per command.
segments="$(printf '%s' "$norm" | sed -e 's/&&/\n/g' -e 's/||/\n/g' -e 's/[;|&(){}]/\n/g')"

B='(^|[^a-z0-9_.-])'   # left word boundary
E='([^a-z0-9_-]|$)'    # right word boundary
# S joins "word ... later-word": a separator after the first word, then optionally anything
# ending in a boundary character. (Writing ${E}.*${B} instead would never match adjacent
# words, because ${E} consumes the separator that ${B} needs.)
S='[^a-z0-9_-](.*[^a-z0-9_.-])?'

# ---------------------------------------------------------------- Terraform
if m "$norm" "${B}(terraform|tofu|terragrunt)( +-[^ ]+)*( +run-all)? +(apply|destroy)${E}"; then
  block "terraform apply or terraform destroy" \
    "Applying or destroying infrastructure from an agent tool call bypasses the reviewed-plan human gate." \
    "infra-engineer runs terraform fmt/validate/plan; after human approval of the plan checksum, deploy-engineer runs the approved scripts/deploy.sh (see /deploy). Destruction goes only through human-invoked scripts/cleanup.sh."
fi
if m "$norm" "${B}(terraform|tofu|terragrunt)${S}(-auto-approve|force-unlock|taint|untaint|import|state +(rm|mv|push|replace-provider)|workspace +delete)${E}"; then
  block "state-mutating or auto-approved Terraform command" \
    "Terraform state changes and auto-approval are irreversible or bypass plan review." \
    "Describe the needed state change in a work order for infra-engineer and escalate to the human; state operations are human-gated."
fi

# ---------------------------------------------------------------- Git
while IFS= read -r seg; do
  [[ -z "${seg// }" ]] && continue
  m "$seg" "${B}git${E}" || continue
  # git --output / --output=FILE (and unambiguous abbreviations such as --out=) writes a file
  # with no permission prompt, because git diff/log/show are allow-listed (review finding C1).
  if m "$seg" "(^| )--ou(\$|[^r])|(^| )--output"; then
    block "git command with --output (git diff/log/show/format-patch --output=FILE)" \
      "git --output writes or overwrites an arbitrary file, including hooks and constitutional files, from an allow-listed read-only command." \
      "Use plain read-only git status, git diff, git log, or git show and read their output from the tool result. Never redirect git output into a file."
  fi
  if m "$seg" "${B}git${S}push${E}"; then
    if m "$seg" "(^| )(--force|--force-with-lease(=[^ ]*)?|--force-if-includes|--mirror|--delete|--prune|-[a-z]*f[a-z]*|-[a-z]*d[a-z]*)( |$)|( )\+[^ ]+|( ):[^ ]+"; then
      block "force push or remote ref deletion (git push --force, -f, --force-with-lease, +refspec, --delete, :ref, --mirror)" \
        "Force pushes and remote deletions rewrite or destroy shared history." \
        "Agents never push. The human reviews the phase and pushes normally. If history really must be rewritten, the human does it outside Claude Code."
    fi
  fi
  if m "$seg" "${B}git${S}(reset +--hard|clean( +-[a-z]+)* +-[a-z]*f[a-z]*|branch +(-d +-f|-f +-d|-[a-z]*d[a-z]*f[a-z]*|-[a-z]*f[a-z]*d[a-z]*|--delete +--force|-d)|filter-branch|filter-repo|reflog +expire|update-ref +-d)${E}"; then
    block "history-destroying or work-destroying Git command (reset --hard, clean -f, branch -D, filter-branch, reflog expire, update-ref -d)" \
      "These commands discard commits or uncommitted work irreversibly; agents never change repository history." \
      "Use read-only git status/diff/log/show. Ask the human to perform history or cleanup operations."
  fi
  if m "$seg" "${B}git${S}rebase${E}|${B}git${S}commit${E}(.* )?--amend${E}"; then
    block "git rebase or git commit --amend" \
      "Rebasing and amending rewrite repository history; agents never commit or change history." \
      "Agents never commit. Report your changes; the human commits."
  fi
  if m "$seg" "${B}git${S}stash${E}" && m "$seg" "(^| )(drop|clear|pop)( |$)|(^| )(--include-untracked|--all|-[a-z]*[ua][a-z]*)( |$)"; then
    block "git stash that drops entries or includes untracked files (stash drop, clear, pop, -u, --include-untracked, -a, --all)" \
      "Stashing untracked files removes them from the working tree (including untracked control-plane files), and drop, clear, and pop discard stash entries." \
      "Leave the working tree as it is. Use read-only git status and git diff; the human manages stashes."
  fi
  # git checkout with a pathspec (git checkout -- . / -- DIR / -- FILE, or git checkout .)
  # discards uncommitted work; branch switching without a pathspec is not blocked here.
  if m "$seg" "${B}git${S}checkout${E}" && m "$seg" "(^| )--( |$)|(^| )(\.|\./|\./\*|\*|:/|:/\.)( |$)"; then
    block "git checkout with a pathspec (git checkout -- . / -- <dir> / -- <file>, git checkout .)" \
      "Checking out paths overwrites uncommitted work in the working tree irreversibly." \
      "Leave the working tree as it is and report; the human discards changes if needed."
  fi
  # git restore modifies the working tree unless it is limited to --staged without --worktree.
  # Only the long form --staged counts: after lowercasing, -S (staged) and -s (source) collide.
  if m "$seg" "${B}git${S}restore${E}"; then
    if ! m "$seg" "(^| )--staged( |$)" || m "$seg" "(^| )(--worktree|-w)( |$)"; then
      block "git restore of working-tree paths (git restore ., git restore <dir>, git restore <file>)" \
        "Restoring working-tree paths discards uncommitted work irreversibly." \
        "Leave the working tree as it is and report; the human discards changes if needed. Unstaging with git restore --staged alone is not blocked by this rule."
    fi
  fi
done <<< "$segments"

# ---------------------------------------------------------------- AWS
if m "$norm" "${B}aws${E}"; then
  if m "$norm" "${B}s3 +rb${E}" ; then
    block "aws s3 rb (bucket removal)" \
      "Removing S3 buckets destroys raw, curated, graph, or evidence data." \
      "Bucket lifecycle is Terraform-managed. Cleanup runs only through human-invoked scripts/cleanup.sh after a resource inventory."
  fi
  while IFS= read -r seg; do
    [[ -z "${seg// }" ]] && continue
    if m "$seg" "${B}s3 +rm${E}"; then
      block "S3 object deletion (aws s3 rm, with or without --recursive)" \
        "Deleting S3 objects can erase raw, curated, graph, vector, or evidence data irreversibly." \
        "Use S3 lifecycle policies in Terraform, or human-invoked scripts/cleanup.sh after a resource inventory."
    fi
    if m "$seg" "${B}s3 +mv${E}" && m "$seg" "--recursive${E}"; then
      block "recursive S3 move (aws s3 mv --recursive)" \
        "A recursive move deletes every source object." \
        "Use S3 lifecycle policies in Terraform, or human-invoked scripts/cleanup.sh after a resource inventory."
    fi
    if m "$seg" "${B}s3 +sync${E}" && m "$seg" "--delete${E}"; then
      block "aws s3 sync --delete" \
        "sync --delete removes destination objects that are absent locally." \
        "Sync without --delete, or route deletion through human-invoked scripts/cleanup.sh."
    fi
  done <<< "$segments"
  if m "$norm" "${B}emr +(terminate-clusters|terminate-job-flows|create-cluster|run-job-flow|modify-instance-groups|modify-instance-fleet|add-instance-groups|add-instance-fleet|put-managed-scaling-policy|remove-managed-scaling-policy|put-auto-scaling-policy|remove-auto-scaling-policy|set-termination-protection|set-visible-to-all-users)${E}"; then
    block "unreviewed EMR termination, creation, or scaling command" \
      "EMR termination loses running work; creation and scale-out create unbounded cost. Both require a reviewed, bounded manifest." \
      "Run the approved bounded pipeline through scripts/run-bounded-pipeline.sh (see /run-pipeline) or an approved experiment manifest (see /experiment), with human approval."
  fi
  if m "$norm" "${B}(secretsmanager +get-secret-value|ssm +get-parameters?( .*)? +--with-decryption|kms +decrypt)${E}"; then
    block "reading secret values through the AWS CLI" \
      "Secret values must never enter an agent transcript or log." \
      "Services read secrets from Secrets Manager at runtime through their IAM role. Refer to secrets by name only."
  fi
  if m "$norm" "${B}aws${E}.* (delete-[a-z0-9-]+|batch-delete-[a-z0-9-]+|terminate-[a-z0-9-]+|purge-[a-z0-9-]+|schedule-key-deletion|disable-key|deregister-[a-z0-9-]+|remove-[a-z0-9-]+|drop-[a-z0-9-]+|reset-db-[a-z0-9-]+|failover-[a-z0-9-]+|batch-write-item)${E}"; then
    block "destructive AWS operation (delete, terminate, purge, KMS key deletion or disable, deregister, remove, batch-write) on S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS, EMR, or another service" \
      "Destructive cloud operations are irreversible and are not an approved implementation path." \
      "Infrastructure changes go through reviewed Terraform (infra-engineer) and approved scripts (deploy-engineer) after human approval; data deletion goes only through human-invoked scripts/cleanup.sh."
  fi
fi

# ---------------------------------------------------------------- Database statements
if m "$norm" "${B}(drop +(table|database|schema|graph|index|keyspace|collection)|truncate +table|detach +delete|clear +(all|default|named|graph)|drop +(all|default|named|silent))${E}|\.drop\( *\)|databasereset|${B}match${S}delete${E}"; then
  block "destructive database statement (DROP, TRUNCATE, MATCH ... DELETE, DETACH DELETE, SPARQL DROP/CLEAR, Gremlin drop(), Neptune database reset)" \
    "Dropping or clearing graph or table data destroys loaded state and evidence." \
    "storage-engineer uses idempotent, parameterized loads; data removal requires human approval and the cleanup path."
fi

# ---------------------------------------------------------------- Broad recursive deletion
root_lc="$(printf '%s' "${CLAUDE_PROJECT_DIR:-$PWD}" | tr '[:upper:]' '[:lower:]')"
root_lc="${root_lc%/}"
broad_name='^(\.|\.\.|\*|\.\*|~|\$home|\$\{home\}|\.git|\.claude|modules|datasets|infra|scripts|tests|prompts|experiments|load-tests|reports|docs|project|src)$'
while IFS= read -r seg; do
  [[ -z "${seg// }" ]] && continue
  m "$seg" "${B}rm${E}" || continue
  # shellcheck disable=SC2206
  words=( $seg )
  seen_rm=0; recursive=0; targets=()
  for w in "${words[@]}"; do
    if [[ $seen_rm -eq 0 ]]; then
      [[ "$w" == "rm" || "$w" == */rm ]] && seen_rm=1
      continue
    fi
    case "$w" in
      --recursive) recursive=1 ;;
      --*) ;;
      -*) [[ "$w" == *r* ]] && recursive=1 ;;
      *) targets+=("$w") ;;
    esac
  done
  [[ $seen_rm -eq 1 && $recursive -eq 1 ]] || continue
  for t in "${targets[@]}"; do
    t2="${t%/}"; t2="${t2%/\*}"; t2="${t2#./}"
    if [[ -z "$t2" || "$t2" == "/" || "$t2" == "/*" || "$t2" == '$'* || "$t2" == *'..'* \
          || "$t2" =~ $broad_name || "$t2" =~ ^/[^/]+$ || "$t2" =~ ^/home/[^/]+$ || "$t2" =~ ^/mnt/[a-z]$ \
          || "$t2" =~ ^~/[^/]+$ || "$t2" == "$root_lc" ]]; then
      block "recursive deletion of a broad path ($t)" \
        "rm -r/-rf on root, home, the repository, an owned top-level tree, a parent path, a glob, or an unexpanded variable is irreversible." \
        "Delete specific build outputs by explicit literal path (for example a module's target/ directory), or ask the human."
    fi
  done
done <<< "$segments"
if m "$norm" "${B}find +(/|~|\\\$home)( |$).*-delete${E}|${B}(mkfs(\.[a-z0-9]+)?|shred)${E}|${B}dd${E}.* of=/dev/"; then
  block "disk-destroying command (find / -delete, mkfs, shred, dd to a device)" \
    "These commands destroy file systems or devices irreversibly." \
    "Ask the human."
fi

# ---------------------------------------------------------------- Environment dumps
# The Bash tool inherits the human's environment, which can hold tokens (for example
# GITHUB_PERSONAL_ACCESS_TOKEN) and AWS keys. Commands that print the whole environment are
# blocked. Interpreter-level reads (python -c os.environ and similar) are not detected.
env_block() {
  block "environment dump ($1)" \
    "The shell environment can contain real secret values (tokens, AWS keys); printing it puts them into the agent transcript." \
    "Refer to environment variables by name only. To check that a variable is set without printing it, use: test -n \"\${NAME+x}\" && echo set."
}
if m "$norm" "/proc/[^ ]*environ"; then env_block "/proc/*/environ"; fi
while IFS= read -r seg; do
  [[ -z "${seg// }" ]] && continue
  # shellcheck disable=SC2206
  words=( $seg )
  i=0
  # Skip command prefixes that run the next word.
  while (( i < ${#words[@]} )) && [[ "${words[$i]}" =~ ^(sudo|command|builtin|exec|nohup|time|nice|[a-z_][a-z0-9_]*=.*)$ ]]; do
    i=$((i + 1))
  done
  (( i < ${#words[@]} )) || continue
  first="${words[$i]##*/}"
  rest=( "${words[@]:$((i + 1))}" )
  case "$first" in
    printenv) env_block "printenv" ;;
    env)
      # env with no command word after options and NAME=value assignments prints the environment.
      has_cmd=0; skip_next=0
      for w in "${rest[@]}"; do
        if (( skip_next )); then skip_next=0; continue; fi
        case "$w" in
          -u|--unset|-c|--chdir|-s|--split-string|-p) skip_next=1 ;;
          -*) ;;
          *=*) ;;
          *) has_cmd=1; break ;;
        esac
      done
      (( has_cmd )) || env_block "env with no command"
      ;;
    set)
      (( ${#rest[@]} == 0 )) && env_block "set with no arguments"
      ;;
    export)
      if (( ${#rest[@]} == 0 )) || [[ "${rest[0]}" == -p ]]; then env_block "export -p or bare export"; fi
      ;;
    declare|typeset)
      if (( ${#rest[@]} == 0 )) || m "${rest[*]}" "(^| )-[a-z]*[xp][a-z]*( |$)"; then env_block "declare -x, declare -p, or bare declare"; fi
      ;;
  esac
done <<< "$segments"
# jq-family environment access (review F1). jq, gojq, and jaq expose the whole environment as
# the builtin env and the variable $ENV; yq exposes env(...) and strenv(...). These can appear
# anywhere in a filter, including inside braces, brackets, parentheses, and string
# interpolation such as "\(env)", and the segment split above breaks such filters apart. So
# when the command invokes a jq-family tool anywhere, the entire normalized command is checked,
# not only one segment. In $norm, quotes and backslashes are spaces and text is lowercased, so
# '{a:env}', '(env)', '"\(env)"', '[env]', 'env|keys', and '$ENV.HOME' all contain env or $env
# delimited by non-word characters. Over-blocking (for example a file named env.json in the
# same command, or a command that only mentions jq) is accepted (docs/agents.md section 9).
if m "$norm" "${B}(jq|gojq|jaq|yq)${E}"; then
  if m "$norm" "\\\$env${E}|${B}(str)?env${E}"; then
    env_block "jq, gojq, jaq, or yq using env, \$ENV, or strenv"
  fi
fi

# ---------------------------------------------------------------- Secret material
if m "$norm" "(^|[^a-z0-9_])\.env(\.[a-z0-9_.-]+)?([^a-z0-9_]|$)|(^|[^a-z0-9_.-])\.?secrets?/|\.aws/(credentials|sso|cli/cache)|\.ssh/|id_(rsa|dsa|ecdsa|ed25519)|\.(pem|key|p12|pfx|jks|keystore)([^a-z0-9_]|$)|credentials\.json|credentials\.tfrc\.json|\.terraform\.d/credentials|\.config/gh([/ ]|$)|\.kube([/ ]|$)|\.gnupg([/ ]|$)|\.netrc|\.pgpass|\.git-credentials|\.docker/config\.json|\.tfstate"; then
  block "command referencing secret material (.env files, secrets/ directories, private keys and keystores, AWS, Terraform, GitHub CLI, Docker, Kubernetes, or other credential files, Terraform state)" \
    "Secret values must never be read into an agent transcript, printed, or copied, whether through cat, less, head, tail, grep, source, cp, or any other command." \
    "Use AWS Secrets Manager at runtime and refer to secrets by environment-variable name only. Use committed placeholder templates for local configuration. If a human needs the value, the human reads it outside Claude Code."
fi

exit 0
