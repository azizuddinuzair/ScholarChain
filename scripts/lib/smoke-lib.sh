# shellcheck shell=bash
# scripts/lib/smoke-lib.sh -- response checks of scripts/smoke-test.sh. Owner: infra-engineer.
# Sourced after scripts/lib/common.sh, never executed; covered by scripts/tests/test-scripts.sh.
# Every function reads a saved response body (a file) or the benchmark files and calls nothing
# remote. None of them prints a token or a header.
#
# Phase 14 retrieval repair, step 5: window 1's smoke run accepted a 200 that abstained with
# EMPTY_EVIDENCE (it failed only later, for a missing evidence ID, without saying why), took the
# first evidence ID anywhere in the body (removed claims included), and polled a FAILED job for its
# whole budget. These checks make each of those an explicit failure with its reason.

if [[ -n ${SM_LIB_LOADED:-} ]]; then
  return 0
fi
SM_LIB_LOADED=1

# Benchmark kinds whose expected result is an answer with evidence (not an abstention).
readonly SM_ANSWER_KINDS='["rank","rankWithOrdering","teamSize","topTeamSize","coauthors","community","component","path","pathFact","temporalRank","temporalResearcher","institution","topic"]'

# sm_known_answer EXPECTED_FILE QUESTION_ID -- prints "<researcherId>\t<windowId>" for the graph
# probe: the researcher the question's expected answer is about (researcherId, sourceId, the first
# resolved candidate, or the first ranked researcher) and its window. Returns 2 when the question is
# missing, or when its expected result is not an answer with evidence (an abstention, an ambiguous
# or unknown name, a bait or injection question, or a path that is not connected), because the
# smoke test fails on every abstention.
sm_known_answer() {
  local file=$1 id=$2 out
  out="$(jq -r --arg id "$id" --argjson kinds "$SM_ANSWER_KINDS" '
    [.questions[] | select(.id == $id)] | first |
    if . == null then "MISSING"
    elif (.expected.kind as $k | $kinds | index($k)) == null then "NOT_ANSWER " + (.expected.kind // "none")
    elif .expected.kind == "pathFact" and .expected.hopCount == null then "NOT_ANSWER pathFact without a path"
    else
      (.expected.researcherId // .expected.sourceId //
        ([(.expected.resolution // {}) | to_entries[] | .value.candidateIds[0]?] | map(select(. != null)) | first) //
        ([.expected.ranking[]?.researcherId] | first) // "") as $r |
      "OK\t" + $r + "\t" + (.expected.windowId // .check.windowId // "")
    end' "$file")" || return 2
  case $out in
    OK$'\t'*)
      printf '%s\n' "${out#OK$'\t'}"
      return 0
      ;;
    MISSING)
      sc_err "question ${id} is not in ${file}"
      return 2
      ;;
    *)
      sc_err "question ${id} is not a known-answer question (${out#NOT_ANSWER }); choose one whose expected result is an answer with evidence"
      return 2
      ;;
  esac
}

# sm_answer_verdict FILE -- the answer check for a known-answer query. FILE is a query-answer-v1
# body (the answer under .answer) or a bare answer-response body. Prints one of
#   ANSWERED <first evidence ID of the first verified claim>   (returns 0)
#   ABSTAINED <reasons>     the answer abstained (EMPTY_EVIDENCE, RETRIEVAL_STAGE_FAILED, ...)
#   NO_EVIDENCE             not abstained, but no verified claim cites an evidence ID
#   NOT_ANSWER              the body is not an answer (an api-error-v1 body, empty, not JSON)
# and returns 1 for every verdict except ANSWERED.
sm_answer_verdict() {
  local file=$1 v
  v="$(jq -r '
    (if type == "object" and (.answer | type) == "object" then .answer else . end) as $a |
    if ($a | type) != "object" or (($a.schemaVersion // "") | startswith("answer-response-") | not) then "NOT_ANSWER"
    elif $a.abstained == true or ((($a.abstentionReasons // []) | length) > 0) then
      "ABSTAINED " + ((($a.abstentionReasons // []) | join(",")) | if . == "" then "(no reason given)" else . end)
    else ([($a.verifiedClaims // [])[] | (.evidenceIds // [])[]] | map(select(type == "string" and length > 0))) as $e |
      if ($e | length) == 0 then "NO_EVIDENCE" else "ANSWERED " + $e[0] end
    end' "$file" 2>/dev/null)" || v="NOT_ANSWER"
  [[ -n $v ]] || v="NOT_ANSWER"
  printf '%s\n' "$v"
  [[ $v == "ANSWERED "* ]]
}

# sm_probe_verdict FILE -- the graph-probe check. Prints
#   OK <n> reads                                       (returns 0)
#   FAILED <name>:<errorClass> ...                     a read with ok=false, or allOk not true
#   NOT_PROBE                                          not a probe report (or no read at all)
# and returns 1 for every verdict except OK. Only names and error classes are printed (the probe
# never returns store messages).
sm_probe_verdict() {
  local file=$1 v
  v="$(jq -r '
    if type != "object" or (.results | type) != "array" or (.results | length) == 0 then "NOT_PROBE"
    elif .allOk == true and all(.results[]; .ok == true) then "OK \(.results | length) reads"
    else "FAILED " + ([.results[] | select(.ok != true) | "\(.name // "?"):\(.errorClass // "none")"] |
      if length == 0 then "allOk=false" else join(" ") end)
    end' "$file" 2>/dev/null)" || v="NOT_PROBE"
  [[ -n $v ]] || v="NOT_PROBE"
  printf '%s\n' "$v"
  [[ $v == "OK "* ]]
}

# sm_job_poll_state STATUS FILE -- what a poller of GET /v1/jobs/{id}/result does next. Prints
#   DONE                      200: the answer is ready
#   WAIT                      409 JOB_NOT_FINISHED, 429, or a 5xx (transient; poll again)
#   FAILED <message>          409 INCOMPATIBLE_STATE: the job finished and failed (stop)
#   STOP <status> <error>     anything else (stop)
sm_job_poll_state() {
  local status=$1 file=$2 err msg
  err="$(jq -r '.error // empty' "$file" 2>/dev/null || true)"
  case $status in
    200) printf 'DONE\n' ;;
    409)
      case $err in
        JOB_NOT_FINISHED) printf 'WAIT\n' ;;
        INCOMPATIBLE_STATE)
          msg="$(jq -r '.message // empty' "$file" 2>/dev/null || true)"
          printf 'FAILED %s\n' "${msg:-the job failed}"
          ;;
        *) printf 'STOP 409 %s\n' "${err:-unknown}" ;;
      esac
      ;;
    429 | 5??) printf 'WAIT\n' ;;
    *) printf 'STOP %s %s\n' "${status:-none}" "${err:-unknown}" ;;
  esac
}
