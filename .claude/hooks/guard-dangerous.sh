#!/usr/bin/env bash
# guard-dangerous.sh - PreToolUse hook for the Bash tool (constitutional, owned by factory-engineer).
#
# Reads the Claude Code hook JSON from stdin, extracts tool_input.command, and blocks
# destructive, history-changing, environment-dumping, or secret-reading commands by exiting 2
# with an actionable reason on stderr. Patterns match anywhere in the command string,
# including inside echo arguments and quotes, so a probe such as: echo 'terraform destroy'
# is blocked without being executed. Amendment 5 makes one narrowing: set( as a function call
# is not the shell set builtin (see the environment-dump rule). It also strengthens
# segmenting: commands are split into segments on every newline and every carriage return as
# well as on ; | & ( ) { } && ||, with no backslash-newline continuation join, and the
# newline-joined segments are still checked too, so a multi-line command is judged line by
# line. The environment-dump rule judges only the first word after a fixed prefix list, so
# shell reserved words, leading redirections, eval, prefix-word options, and redirected
# arguments hide a dump from it (Phase 4 repair 02, ruling 7: KNOWN-GAP, docs/agents.md
# section 9). The secret-material rule is unchanged, so prose such as
# echo "the .key field" or echo "never read .env files" stays blocked (accepted over-blocking,
# docs/agents.md section 9). Amendment 7 adds explicit DynamoDB rules (delete-table,
# delete-backup, delete-item, delete-global-table, deletion-protection and point-in-time-recovery
# disabling, replica deletion, and batch, transactional, or PartiQL deletes) and explicit S3
# Vectors rules (delete-index, delete-vector-bucket, delete-vectors, delete-vector-bucket-policy);
# it removes or narrows no existing pattern.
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
# Line-preserving normalization (amendment 5): the same as $norm, except that every newline
# and every carriage return is kept as a line break instead of being joined into a space.
# There is deliberately no backslash-newline continuation join (Phase 4 repair 02, ruling 1):
# deciding whether a backslash continues a line needs real shell parsing (an escaped backslash,
# a backslash inside a comment or inside quotes does not continue), and a wrong join hides the
# next line. So every line is judged as its own command. Accepted over-block: a continued
# command is cut at the line break, so env FOO=1 \ followed by sbt check on the next line is
# judged as a bare env and blocked, and a continued line that begins with a dump word (ls \
# followed by env) is blocked too. The newline-joined $norm segments are still checked, so
# flags that span a continued line (git push origin main \ followed by --force) are caught.
nl_norm="$(printf '%s' "$cmd" | tr '[:upper:]' '[:lower:]' | tr "\"'\\\\\`" '     ' | tr '\t\r' ' \n' | tr -s ' ')"
# split_segments TEXT: one segment per line, splitting on newline (and carriage return,
# already a newline in $nl_norm) as well as on && || ; | & ( ) { }.
split_segments() { printf '%s\n' "$1" | sed -e 's/&&/\n/g' -e 's/||/\n/g' -e 's/[;|&(){}]/\n/g'; }
# Segments: split on command separators so flags are judged per command. Every segment loop
# checks both the line-split segments of $nl_norm (a newline separates commands) and the
# segments of the newline-joined $norm, so a newline inside a quoted argument cannot split one
# command's flags apart. Checking more segments only adds blocks; no segment check exempts.
segments="$(split_segments "$nl_norm"; split_segments "$norm")"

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
  # Amendment 7 (autograder finding R03): explicit DynamoDB and S3 Vectors rules. They run
  # before the generic destructive-AWS rule below so that the message names the service, and
  # they only add blocks: the generic rule still blocks every aws delete-*, batch-write-item,
  # and the rest. They match the whole normalized command ($norm), so the command is also
  # caught inside bash -c / sh -c, after env or VAR=value prefixes, across line continuations
  # and newlines, and anywhere in && ; || chains. ${S} allows global options such as --region
  # between the service and the operation. Arguments are checked on the whole command, not per
  # segment, because the segment split breaks JSON arguments ({"Delete": ...}) apart.
  # Commands whose request body is read from a file (file://, fileb://, --cli-input-json,
  # --cli-input-yaml) cannot be inspected, so the argument-dependent rules fail closed on them.
  ddb_who="DynamoDB tables, backups, deletion protection, and point-in-time recovery are Terraform-managed: infra-engineer changes infra/terraform/ and deploy-engineer applies it through the approved scripts/deploy.sh after human approval of the plan (see /deploy). Item writes go through storage-engineer's idempotent loaders. Data deletion goes only through human-invoked scripts/cleanup.sh after a resource inventory."
  uninspectable='file://|fileb://|--cli-input-(json|yaml)'
  if m "$norm" "${B}dynamodb${S}(delete-table|delete-backup|delete-item|delete-global-table|delete-resource-policy)${E}"; then
    # delete-global-table is listed defensively; the AWS CLI may not have it (global-table
    # replicas are removed through update-table or update-global-table, matched below).
    block "DynamoDB deletion (aws dynamodb delete-table, delete-backup, delete-item, delete-global-table, delete-resource-policy)" \
      "Deleting a DynamoDB table, backup, item, or policy destroys run ledgers, serving data, or recovery points irreversibly." \
      "$ddb_who"
  fi
  if m "$norm" "${B}dynamodb${S}(update-table|update-global-table|update-global-table-settings)${E}" \
      && m "$norm" "--no-deletion-protection-enabled|deletionprotectionenabled[ =:]*false|${B}delete${E}|${uninspectable}"; then
    block "DynamoDB update that disables deletion protection or deletes a replica (aws dynamodb update-table --no-deletion-protection-enabled, DeletionProtectionEnabled=false, --replica-updates Delete, or a request body read from a file)" \
      "Disabling deletion protection or removing a global-table replica removes the safeguard against irreversible table loss, or deletes data outright." \
      "$ddb_who"
  fi
  if m "$norm" "${B}dynamodb${S}update-continuous-backups${E}" \
      && { m "$norm" "pointintimerecoveryenabled[ =:]*false|${uninspectable}" || ! m "$norm" "pointintimerecoveryenabled[ =:]*true"; }; then
    block "DynamoDB update-continuous-backups that disables point-in-time recovery (PointInTimeRecoveryEnabled=false, or any form that does not explicitly enable it)" \
      "Disabling point-in-time recovery deletes the table's continuous backups and the ability to restore after data loss." \
      "$ddb_who"
  fi
  if m "$norm" "${B}dynamodb${S}(batch-write-item|transact-write-items|execute-statement|batch-execute-statement|execute-transaction)${E}" \
      && m "$norm" "deleterequest|${B}delete${E}|${uninspectable}"; then
    block "DynamoDB batch or transactional write that deletes items (batch-write-item or transact-write-items with DeleteRequest or Delete, PartiQL DELETE, or a request body read from a file)" \
      "Bulk and transactional deletes erase DynamoDB items irreversibly." \
      "$ddb_who"
  fi
  if m "$norm" "${B}s3vectors${S}(delete-index|delete-vector-bucket|delete-vectors|delete-vector-bucket-policy)${E}"; then
    block "S3 Vectors deletion (aws s3vectors delete-index, delete-vector-bucket, delete-vectors, delete-vector-bucket-policy)" \
      "Deleting S3 Vectors indexes, buckets, vectors, or bucket policies destroys embeddings that are expensive to rebuild, or removes their access controls." \
      "Vector buckets, indexes, and policies are Terraform-managed: infra-engineer changes infra/terraform/ and deploy-engineer applies it through the approved scripts/deploy.sh after human approval (see /deploy). Vector writes go through storage-engineer's idempotent loaders. Data deletion goes only through human-invoked scripts/cleanup.sh after a resource inventory."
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
# Amendment 5, narrowing (a): the word set immediately followed by optional spaces and ( is a
# function call (Python set([..]), or a shell function definition set() {..}), never the shell
# set builtin, which cannot be followed by ( . It is renamed set_fn( before segmenting, so the
# ( separator no longer leaves a bare "set" segment. A bare set, ( set ), $(set), and set | ..
# still reach the set rule below. Only spaces may sit between set and ( : in the line-split
# text a newline after set ends the command, so set on its own line followed by (true) is
# still a bare set segment. Like the other segment loops, this loop checks the line-split
# segments and the newline-joined segments.
set_fn_rewrite() { printf '%s' "$1" | sed -E 's/(^|[^a-z0-9_.-])set *\(/\1set_fn(/g'; }
env_segments="$(split_segments "$(set_fn_rewrite "$nl_norm")"; split_segments "$(set_fn_rewrite "$norm")")"
# KNOWN-GAP (Phase 4 repair 02, ruling 7; docs/agents.md section 9): this loop judges only the
# first word after the fixed prefix list below. A leading shell reserved word or operator
# (if true; then printenv; fi, ! printenv), eval, a leading redirection (2>/dev/null printenv),
# an option or argument of a prefix word (command -p printenv, nice -n 5 printenv,
# timeout 5 printenv), a prefix word not in the list (stdbuf), or a redirection among the
# arguments (set > /tmp/e, env > /tmp/e) lets a dump through. The leading-form deny rules in
# .claude/settings.json do not match these forms; the permission prompt and the CLAUDE.md
# guard rule are the remaining layer.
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
  # Amendment 5: a shell given -c (sh -c 'set', bash -lc set) runs the words after -c, so they
  # are judged as the command. Quotes are already spaces in $norm.
  if [[ "${words[$i]##*/}" =~ ^(sh|bash|zsh|dash|ksh|mksh)$ ]]; then
    j=$((i + 1))
    while (( j < ${#words[@]} )) && [[ "${words[$j]}" == -* ]]; do
      if [[ "${words[$j]}" =~ ^-[a-z]*c[a-z]*$ ]]; then i=$((j + 1)); break; fi
      j=$((j + 1))
    done
    while (( i < ${#words[@]} )) && [[ "${words[$i]}" =~ ^(sudo|command|builtin|exec|nohup|time|nice|[a-z_][a-z0-9_]*=.*)$ ]]; do
      i=$((i + 1))
    done
    (( i < ${#words[@]} )) || continue
  fi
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
done <<< "$env_segments"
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
