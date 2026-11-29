#!/usr/bin/env bash
# scripts/check.sh -- the repository's local quality gate. Owner: infra-engineer.
#
# Runs, in order, and reports PASS / FAIL / SKIPPED for each (NN = log file prefix; the step
# markers count one more, because STEP 01 prepares the log directory):
#   01 agent-file validation        bash .claude/hooks/validate-agent-files.sh
#   02 JSON parse of the settings   .claude/settings.json and .mcp.json
#   03 shell syntax                 bash -n on .claude/hooks/*.sh, scripts/*.sh, scripts/lib/*.sh
#   04 hook test suite              bash .claude/hooks/test-hooks.sh
#   04s script test suite           bash scripts/tests/test-scripts.sh (offline; stubs for the AWS
#                                   CLI and Terraform; dry runs of smoke-test.sh and cleanup.sh)
#   05 scalafmt check               sbt -batch scalafmtCheckAll scalafmtSbtCheck
#   06 sbt check                    sbt -batch check (the definition of done; refreshes the test
#                                   marker through markTestRun only when the tests pass)
#   07 terraform fmt -check         over infra/terraform
#   08 terraform validate           per environment, after `terraform init -backend=false`
#   09 shellcheck                   on scripts/**/*.sh, only if shellcheck is installed (blocking)
#   09a shellcheck (advisory)       on .claude/hooks/*.sh, only if shellcheck is installed; prints
#                                   every finding and the count, never fails the run (the hooks are
#                                   constitutional files: fix by ratified amendment, factory-engineer;
#                                   human ruling of 2026-11-29, Phase 14 retrieval repair R3)
# Exits non-zero if any blocking check fails. Makes no AWS call: `terraform init -backend=false` and
# `terraform validate` read no state and call no cloud API.
#
# Guards on sbt: the memory guard (available memory plus free swap >= 1 GiB, else the sbt checks
# are refused and counted as FAIL), and an outer timeout (--sbt-timeout, default 3600 s). The
# scalafmt check runs first so a format error fails fast before the long sbt check.
#
# Usage: scripts/check.sh [--dry-run] [--skip-sbt] [--skip-terraform] [--sbt-timeout SECONDS]
#                         [--log-dir DIR] [--help]
#   --dry-run          print every command and exit 0 without running any of them
#   --skip-sbt         skip checks 05 and 06 (reported as SKIPPED; never counts as a full pass)
#   --skip-terraform   skip checks 07 and 08 (reported as SKIPPED)
#   --sbt-timeout S    outer timeout for each sbt invocation (default 3600)
#   --log-dir DIR      where each check's full output goes (default target/check/<UTC stamp>)
#
# Prerequisites: bash 4+, git, jq or python3, JDK 17 and sbt, Terraform (pinned in versions.tf).
# Step markers: "[check] STEP NN:". Exit codes: 0 all run checks passed, 1 a check failed,
# 2 invalid usage.

set -Eeuo pipefail

# shellcheck source=scripts/lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init "check"

usage() { sc_usage "${BASH_SOURCE[0]}"; }

SKIP_SBT=0
SKIP_TF=0
SBT_TIMEOUT=3600
LOG_DIR=""
while (($# > 0)); do
  case $1 in
    -h | --help)
      usage
      exit 0
      ;;
    --dry-run) DRY=1 ;;
    --skip-sbt) SKIP_SBT=1 ;;
    --skip-terraform) SKIP_TF=1 ;;
    --sbt-timeout)
      [[ $# -ge 2 && $2 =~ ^[0-9]{2,5}$ ]] || sc_die 2 "--sbt-timeout needs a number of seconds"
      SBT_TIMEOUT=$2
      shift
      ;;
    --log-dir)
      [[ $# -ge 2 ]] || sc_die 2 "--log-dir needs a directory"
      LOG_DIR=$2
      shift
      ;;
    *)
      usage >&2
      sc_die 2 "unknown argument: $1"
      ;;
  esac
  shift
done
if [[ ${DRY:-0} == 1 ]]; then sc_enable_dry_run; fi

cd "$SC_REPO_ROOT"
LOG_DIR="${LOG_DIR:-target/check/$(sc_stamp)}"
declare -a RESULTS=()
FAILED=0

record() { RESULTS+=("$(printf '%-28s %s' "$1" "$2")"); }

# check NAME LOGFILE CMD... -- run one check with its output in LOGFILE; print the tail on failure.
check() {
  local name=$1 log=$2 rc
  shift 2
  if ((SC_DRY_RUN)); then
    sc_run "$@"
    record "$name" "DRY-RUN"
    return 0
  fi
  sc_log "RUN: $(sc_quote "$@") > ${log}"
  set +e
  "$@" >"$log" 2>&1
  rc=$?
  set -e
  if ((rc == 0)); then
    sc_log "PASS: ${name}"
    tail -n 3 "$log" | sed "s/^/[${SC_NAME}]   | /"
    record "$name" "PASS"
  else
    sc_err "FAIL: ${name} (exit ${rc}); last 25 lines of ${log}:"
    tail -n 25 "$log" | sed "s/^/[${SC_NAME}]   | /" >&2
    record "$name" "FAIL (exit ${rc}, log ${log})"
    FAILED=1
  fi
}

skip() {
  sc_log "SKIPPED: $1 ($2)"
  record "$1" "SKIPPED ($2)"
}

# shellcheck disable=SC2329 # invoked indirectly by name: check "..." LOG json_parse FILES
json_parse() {
  local f
  for f in "$@"; do
    if command -v python3 >/dev/null 2>&1; then
      python3 -I -c 'import json, sys; json.load(open(sys.argv[1], encoding="utf-8"))' "$f" || return 1
    else
      jq -e . "$f" >/dev/null || return 1
    fi
    printf 'JSON OK: %s\n' "$f"
  done
}

# shellcheck disable=SC2329 # invoked indirectly by name: check "..." LOG syntax_all FILES
syntax_all() {
  local f rc=0
  for f in "$@"; do
    if bash -n "$f"; then printf 'bash -n OK: %s\n' "$f"; else
      printf 'bash -n FAILED: %s\n' "$f"
      rc=1
    fi
  done
  return "$rc"
}

# Usage: shellcheck_advisory LOGFILE FILES... -- run shellcheck on FILES with its output in LOGFILE, print
# every finding and the count, and record ADVISORY. It never sets FAILED.
shellcheck_advisory() {
  local log=$1 rc n
  shift
  if ((SC_DRY_RUN)); then
    sc_run shellcheck -x -f gcc "$@"
    record "shellcheck hooks (advisory)" "DRY-RUN"
    return 0
  fi
  sc_log "RUN (advisory): $(sc_quote shellcheck -x -f gcc "$@") > ${log}"
  # The `|| rc=$?` list keeps the ERR trap (set -E, sc_init) from printing a spurious "FAIL:" marker.
  rc=0
  shellcheck -x -f gcc "$@" >"$log" 2>&1 || rc=$?
  n=$(grep -cE ':[0-9]+:[0-9]+: (error|warning|note|info|style): ' "$log" || true)
  sed "s/^/[${SC_NAME}]   | /" "$log"
  sc_log "shellcheck .claude/hooks: ${n} finding(s) (shellcheck exit ${rc})"
  if ((rc == 0 && n == 0)); then
    sc_log "PASS: shellcheck hooks (advisory)"
    record "shellcheck hooks (advisory)" "PASS"
  else
    sc_log "ADVISORY: constitutional files, fix by ratified amendment (factory-engineer)"
    record "shellcheck hooks (advisory)" "ADVISORY (${n} findings, exit ${rc}, log ${log}; not a failure)"
  fi
}

mapfile -t SHELL_FILES < <(find .claude/hooks scripts -type f -name '*.sh' | sort)
mapfile -t SCRIPT_SHELL_FILES < <(find scripts -type f -name '*.sh' | sort)
mapfile -t HOOK_SHELL_FILES < <(find .claude/hooks -type f -name '*.sh' | sort)

sc_step "prepare (log directory ${LOG_DIR})"
sc_run mkdir -p "$LOG_DIR"
sc_log "revision $(sc_git_sha); ${#SHELL_FILES[@]} shell files"

sc_step "agent-file validation"
check "agent-file validation" "$LOG_DIR/01-validate-agent-files.log" bash .claude/hooks/validate-agent-files.sh

sc_step "JSON parse of the settings"
JSON_FILES=(.claude/settings.json)
[[ -f .mcp.json ]] && JSON_FILES+=(.mcp.json)
check "settings JSON parse" "$LOG_DIR/02-json.log" json_parse "${JSON_FILES[@]}"

sc_step "bash -n on hooks and scripts"
check "bash -n" "$LOG_DIR/03-bash-n.log" syntax_all "${SHELL_FILES[@]}"

sc_step "hook test suite"
check "hook tests" "$LOG_DIR/04-test-hooks.log" bash .claude/hooks/test-hooks.sh

sc_step "script test suite"
check "script tests" "$LOG_DIR/04s-test-scripts.log" bash scripts/tests/test-scripts.sh

sc_step "scalafmt check"
if ((SKIP_SBT)); then
  skip "scalafmt check" "--skip-sbt"
else
  if sc_memory_ok || ((SC_DRY_RUN)); then
    check "scalafmt check" "$LOG_DIR/05-scalafmt.log" timeout "$SBT_TIMEOUT" sbt -batch scalafmtCheckAll scalafmtSbtCheck
  else
    record "scalafmt check" "FAIL (memory guard: not started)"
    FAILED=1
  fi
fi

sc_step "sbt check"
if ((SKIP_SBT)); then
  skip "sbt check" "--skip-sbt"
else
  if sc_memory_ok || ((SC_DRY_RUN)); then
    check "sbt check" "$LOG_DIR/06-sbt-check.log" timeout "$SBT_TIMEOUT" sbt -batch check
  else
    record "sbt check" "FAIL (memory guard: not started)"
    FAILED=1
  fi
fi

TF_ROOT="infra/terraform"
sc_step "terraform fmt -check"
if ((SKIP_TF)); then
  skip "terraform fmt -check" "--skip-terraform"
else
  sc_require_cmd terraform
  check "terraform fmt -check" "$LOG_DIR/07-terraform-fmt.log" timeout 120 terraform fmt -check -recursive -no-color "$TF_ROOT"
fi

sc_step "terraform validate (init -backend=false)"
if ((SKIP_TF)); then
  skip "terraform validate" "--skip-terraform"
else
  # shellcheck disable=SC2329 # invoked indirectly by name: check "terraform validate" LOG tf_validate
  tf_validate() {
    local d
    for d in "$TF_ROOT"/environments/*/; do
      d=${d%/}
      printf '== %s\n' "$d"
      timeout 600 terraform -chdir="$d" init -backend=false -input=false -no-color || return 1
      timeout 300 terraform -chdir="$d" validate -no-color || return 1
    done
  }
  if ((SC_DRY_RUN)); then
    for d in "$TF_ROOT"/environments/*/; do
      sc_run timeout 600 terraform -chdir="${d%/}" init -backend=false -input=false -no-color
      sc_run timeout 300 terraform -chdir="${d%/}" validate -no-color
    done
    record "terraform validate" "DRY-RUN"
  else
    check "terraform validate" "$LOG_DIR/08-terraform-validate.log" tf_validate
  fi
fi

sc_step "shellcheck (if installed)"
if command -v shellcheck >/dev/null 2>&1; then
  check "shellcheck scripts" "$LOG_DIR/09-shellcheck.log" shellcheck -x "${SCRIPT_SHELL_FILES[@]}"
  shellcheck_advisory "$LOG_DIR/09a-shellcheck-hooks-advisory.log" "${HOOK_SHELL_FILES[@]}"
else
  skip "shellcheck scripts" "NOT INSTALLED"
  skip "shellcheck hooks (advisory)" "NOT INSTALLED"
fi

sc_step "summary"
printf '%s\n' "${RESULTS[@]}"
if ((SC_DRY_RUN)); then
  sc_log "RESULT: DRY RUN (nothing was run)"
  exit 0
fi
if ((FAILED)); then
  sc_log "RESULT: FAIL"
  exit 1
fi
if ((SKIP_SBT || SKIP_TF)); then
  sc_log "RESULT: PASS WITH SKIPS (not a full gate)"
else
  sc_log "RESULT: PASS"
fi
exit 0
