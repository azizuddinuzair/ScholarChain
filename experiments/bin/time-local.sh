#!/usr/bin/env bash
# experiments/bin/time-local.sh -- times one local pipeline command for performance-v1.
# Owner: experiment-engineer. Run by the human on the workstation (no AWS). It runs the command
# after "--" unchanged, and writes ONE new CSV (refusing an existing file):
#   size_works,label,stage,start_utc,end_utc,exit_code
# with UTC ISO-8601 times (whole seconds, Z suffix), the format collect.py and summarize.py use.
# The command's own output goes to <out>.log beside the CSV. The exit code is the command's.
#
# Usage: experiments/bin/time-local.sh --size 10000|50000 --stage NAME --label TEXT --out FILE.csv -- <command...>
#   stage: a short name such as hadoop-local or spark-local (letters, digits, hyphens)

set -Eeuo pipefail
export LC_ALL=C TZ=UTC

die() {
  local code=$1
  shift
  printf '[time-local] ERROR: %s\n' "$*" >&2
  exit "$code"
}

SIZE=""
STAGE=""
LABEL=""
OUT=""
while (($# > 0)); do
  case $1 in
    -h | --help)
      sed -n '2,/^set -Eeuo/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    --size)
      [[ $# -ge 2 ]] || die 2 "--size needs a value"
      SIZE=$2
      shift
      ;;
    --stage)
      [[ $# -ge 2 ]] || die 2 "--stage needs a value"
      STAGE=$2
      shift
      ;;
    --label)
      [[ $# -ge 2 ]] || die 2 "--label needs a value"
      LABEL=$2
      shift
      ;;
    --out)
      [[ $# -ge 2 ]] || die 2 "--out needs a value"
      OUT=$2
      shift
      ;;
    --)
      shift
      break
      ;;
    *) die 2 "unknown argument: $1 (the command goes after --)" ;;
  esac
  shift
done
(($# > 0)) || die 2 "no command after --"
[[ $SIZE =~ ^[0-9]{1,9}$ ]] || die 2 "--size must be a positive integer (works in the slice)"
[[ $STAGE =~ ^[a-z0-9][a-z0-9-]{0,40}$ ]] || die 2 "--stage must be lower-case letters, digits and hyphens"
[[ $LABEL =~ ^[A-Za-z0-9._:-]{1,80}$ ]] || die 2 "--label must be 1..80 characters from [A-Za-z0-9._:-]"
[[ -n $OUT ]] || die 2 "--out is required"
[[ ! -e $OUT && ! -e "${OUT}.log" ]] || die 3 "refused: ${OUT} or ${OUT}.log exists (raw results are never overwritten)"
mkdir -p "$(dirname "$OUT")"

start="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
rc=0
"$@" >"${OUT}.log" 2>&1 || rc=$?
end="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
printf 'size_works,label,stage,start_utc,end_utc,exit_code\n%s,%s,%s,%s,%s,%d\n' \
  "$SIZE" "$LABEL" "$STAGE" "$start" "$end" "$rc" >"$OUT"
cat "$OUT"
exit "$rc"
