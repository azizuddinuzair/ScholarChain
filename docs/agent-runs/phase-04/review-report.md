# Session A: code-reviewer final report, 2026-11-14

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 4, Session A, step 2. Adversarial read-only review of constitutional amendment 5 (docs/agent-runs/phase-04/prompt.md, "CODE-REVIEWER WORK ORDER"), with factory-engineer's final report pasted in.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I have no shell. I used only Read and Grep on: /home/rezas/ScholarChain/.claude/hooks/guard-dangerous.sh, /home/rezas/ScholarChain/.claude/hooks/test-hooks.sh (lines 1-280), /home/rezas/ScholarChain/CLAUDE.md (lines 68-80), /home/rezas/ScholarChain/docs/agents.md (section 1, and the amendment 5 text), /home/rezas/ScholarChain/docs/agent-runs/README.md, /home/rezas/ScholarChain/docs/agent-runs/phase-04/prompt.md, /home/rezas/ScholarChain/.claude/settings.json (allow, ask, and Read deny rules), and greps of docs/agent-runs/phase-03/.
TEST RESULTS: I could not run any tests. I have factory-engineer's observed output only: hook suite 194/0/194 before and 248/0/248 after, and validator "RESULT: PASS" (191 PASS, 9 NOTE, 0 FAIL) before and after. I checked by reading that all 54 new cases exist at test-hooks.sh:195-212 and 234-273, with the expectations reported. So the count did go up. The suite has no cases for the regressions below, so it passes on broken behavior. The evidence supports the listed must-block and must-allow cases. It does not support the claim that each narrowing "keeps the threat blocked".

VALIDATION RESULTS:

VERDICT: REQUEST_CHANGES. There are 3 critical findings (two newline regressions and one key-extension regression), 2 major findings (deliberate-evasion regressions in (c), and an old newline gap in the environment-dump check), and 5 minor findings. All of them are owned by factory-engineer.

The root cause of C1, C2, and M2 is the same. guard-dangerous.sh:55 and :389 turn newlines into spaces (`tr '\t\r\n' '   '`) before the text is split into segments. The splits at :57, :234, and :394 separate on `;|&(){}` but never on a newline. So a multi-line Bash command is judged as one segment.

== factory-engineer ==

C1 (critical: regression on a real secret read). guard-dangerous.sh:389 and :392, the git check-ignore exemption.
- Failure input, two lines: `git check-ignore -q x` then `cat .env`.
- How it passes: env_norm becomes `git check-ignore -q x cat .env`, which is one segment. It matches `^ *git( +-[^ ]+)* +check-ignore( |$)` and has no `<`, so `continue` skips it.
- Old behaviour: the old hook matched `.env` anywhere in $norm and blocked this.
- Impact: any multi-line command that starts with `git check-ignore` can read any `.env` file with no obfuscation. Only the permission prompt stands in the way, because `cat` is not allow-listed.
- Missing test: there is no newline case.

C2 (critical: regression on an environment dump; work-order severity rule). guard-dangerous.sh:233-234, the `set *\(` → `set_fn(` rewrite.
- Failure input, two lines: `set` then `(true)`.
- How it passes: $norm becomes `set (true)`, the rewrite turns it into `set_fn(true)`, and no bare `set` segment is left.
- Old behaviour: splitting on `(` left a bare `set` segment, which was blocked.
- Impact: bash runs line 1 as the `set` builtin and prints every variable, including tokens.
- Context: `set` followed by a newline and any other command already got through before this change (see M2). This regression is narrow, but the work order classes it as critical.

C3 (critical: regression on real private-key reads). guard-dangerous.sh:318, key_re.
- What changed: the right-hand delimiter set `[ ;|&)<>}:]` and the stem character set now miss inputs the old `\.(pem|key|...)([^a-z0-9_]|$)` blocked. I verified each of the following against the regex.
  - Backup or suffixed names: `cat server.key.bak`, `cp tls.key.orig /tmp/x`, `cat server.pem.1`, `cat server.key~`. The character after the extension is `.` or `~`, which the right-hand set does not include.
  - A glob suffix: `cat server.key*`, `cat id.pem?`.
  - Characters outside the stem set just before the extension, or anywhere in the path: `cat 'server (1).pem'` (a common duplicate-download name on WSL), `cat "/mnt/c/Users/x/Downloads/key (1).key"`, `cat backup#1/server.key`, `cat old!/tls.key`. `(`, `)`, `#`, and `!` are neither in the stem set nor left delimiters, so no substring can anchor.
- Impact: plain, unobfuscated shell reads of real key material are no longer blocked. The Read deny rule `Read(**/*.key)` (settings.json:79) does not cover shell reads. It also does not cover `*.key.bak`.
- Missing tests: none of these cases is in the suite.
- Suggested direction (the owner decides): make the right-hand context the inverse of what the field-access exemption needs. For example, exempt only a following `,` or `)` where the stem comes right after `(`, instead of allow-listing following characters. Also allow any non-space stem.

M1 (major: regressions in (c) that need deliberate evasion). guard-dangerous.sh:340-394, strip_prose and the check-ignore skip. Each input below was blocked by the old hook (it contains `.env`), and I traced each one through the new code to "allowed".
- `echo "cat .env" > /tmp/x.sh && chmod +x /tmp/x.sh && /tmp/x.sh`
  - No runner matches: `x.sh` fails `${B}sh` because B excludes `.`.
  - There is no unquoted pipe, backtick, or `(`, and cw is `echo`, so the prose is stripped.
- `echo " .env" > /tmp/p; read -r f < /tmp/p; cat $f`
  - `read` removes the leading space, so `$f` is `.env`.
- `git() { cat $2; }; git check-ignore .env`
  - The last segment matches the check-ignore skip, so the shell function reads the file.
- Severity: I rate this major, not critical. The old hook was already beaten by the same class of deliberate evasion. For example, `cat .e''nv` normalizes at :55 to `cat .e nv`, which the old regex missed. The guard rule also forbids this behaviour. The human may raise it to critical under the work-order rule.
- Fix direction: do not apply the check-ignore skip when the command defines a function, and add `chmod`, `read`, and path execution to the strip_prose disqualifiers. Or accept the gap and record it as a KNOWN-GAP with tests.

M2 (major: an old gap, not a regression, in the area this amendment changed). guard-dangerous.sh:55, :57, and :234-286.
- Failure input, two lines: `ls` then `env`. Also `true` then `printenv`, and `true` then `export -p`.
- How it passes: the environment-dump loop looks only at the first word of each segment, and a newline does not start a new segment. These are not blocked before or after amendment 5.
- Impact: an unblocked environment dump. The only remaining layer is the permission prompt.
- Splitting on newlines before the `tr` would also fix C1 and C2.

m1 (minor: disclosed). test-hooks.sh:249-250 and guard-dangerous.sh:315-317.
- Failure input: `cat .key`. It is now allowed and was blocked before.
- Impact: low. A bare dotfile key name is unusual, and `cat dir/.key` is still matched. The owner disclosed it as a KNOWN-GAP, and the human should rule on it explicitly.

m2 (minor). CLAUDE.md:74, guard-rule wording.
- Problem: "The only permitted alternative is reading a file with the Read, Grep, or Glob tool" could be read as permitting a Read or Grep of a secret file after a shell secret read was blocked.
- Mitigation: CLAUDE.md:69 still forbids reading secrets, so this is only a clarity issue.
- Suggestion: add "except secret material (CLAUDE.md, Security and cloud invariants)".

m3 (minor). CLAUDE.md:76, edit-rule wording.
- Problem: "the repository's own committed tools: sbt tasks" is unclear about sbt tasks that are defined in uncommitted build changes during a phase. A build owner could add a task that writes arbitrary files and run it before the human commit.
- Suggestion: say "sbt tasks defined in committed build files", or require that new file-writing tasks are reviewed before they run.
- Scratch-file loophole check: the scratch-execution clause is adequate. The "a script written for the purpose" clause at :75 also covers running a scratch script to edit repository files. I found no loophole there.

m4 (minor: scope). docs/agents.md section 9, the over-blocking paragraph.
- Problem: this edit is outside the three listed changes, which the work order says to leave alone ("change nothing else").
- The owner disclosed it, it is accurate, and it is not an ownership violation, because factory-engineer owns the file. The human decides whether to keep it.
- If C3 or M1 is fixed, this paragraph's description of (b) and (c) must be updated to match.

m5 (minor: process). There are two self-disclosed incidents in the factory-engineer report: scratch redirections, and a second Bash attempt after a block. The human must rule on these. Neither changed a repository file.

Checks that passed:
- Change 1:
  - Both rules are at CLAUDE.md:74-78.
  - They apply to every agent and to the orchestrator.
  - The guard-rule text matches the work-order wording verbatim, plus the human-authorization clause recorded in repair-NN.md.
  - The edit rule includes `tee` and the three allowed-output classes.
  - The orchestrator protocol at docs/agents.md:12-17 is consistent with docs/agent-runs/README.md. The orchestrator writes only agent-report.md, review-report.md, and test-report.md, and verbatim assembly is unaffected.
- Change 3: the section 5 heading and intro are accurate.
  - Amendment 4's commit (4812d68) is a Phase 3 commit.
  - Decision 22 comes from remaining risk 1 only, and the `tests` exemption is in section 4.
  - The cited human-gate.md "Guard and process incidents" section (line 116) and the repair-01.md "Human ruling" sections (lines 149, 163, 181) exist.
- Listed cases: every must-block and must-allow case in the work order has a test with the correct expectation (test-hooks.sh:195-212, 234-248, 251-273).
- settings.json and nothing else changed: the session-start git status lists as modified only guard-dangerous.sh, test-hooks.sh, CLAUDE.md, and docs/agents.md. So settings.json, .mcp.json, .claude/agents/**, and .claude/commands/** are unchanged. The Read deny rules are present at settings.json:72-101.
- No widening: no tool, ownership row, or autonomy was widened.
- Unchanged floor checks: Terraform :67-76, Git :79-127, AWS :130-169, database :172, rm :182-211, disk :212, jq :296-300, and other credential paths :321 (byte-identical alternatives) are unchanged in logic.
- Validator and hook-test output: observed by the owner. I could not reproduce it.

ASSUMPTIONS:
- My behaviour claims for bash come from reading the code and from standard bash semantics. Examples: `read` strips leading IFS whitespace, a newline separates commands, and `set` prints all variables. I did not execute anything.
- I treat the session-start git status snapshot as evidence that settings.json is unchanged.

RISKS:
- Whether `grep -E` matches non-ASCII path characters in `[a-z]` depends on locale. A key path with non-ASCII characters may or may not anchor key_re (question, not verified).
- Even after the repairs, the hook stays heuristic. The old hook was already beaten by quote splicing (`cat .e''nv`).
- The permission prompt is the effective second layer for shell secret reads, because cat, cp, less, and git check-ignore are not allow-listed in settings.json.
- If personal settings.local.json allow rules exist, they would weaken that layer. I did not read the file; it is human-owned.

MANUAL ACTION REQUIRED:
- The human decides on routing C1, C2, C3, M1, and M2 to factory-engineer for repair. The repair should add newline-separated, `.key.bak`/`~`/`*`, parenthesised-path, function-override, script-write, and `read` test cases.
- The human rules on m1 (the `cat .key` KNOWN-GAP), m4 (the scope of the section 9 edit), and m5 (the process incidents).
- After the repair, re-run code-reviewer with the owner's observed test-hooks.sh and validate-agent-files.sh output.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: factory-engineer repair round for C1-C3 and M1-M2 (and minors at the human's discretion), with observed hook-suite and validator output. Then a code-reviewer re-review, then human ratification, commit, and session restart before Phase 4 Session B.

# Repair 01: code-reviewer final report, 2026-11-14

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 4, repair 01, STEP 2. Adversarial read-only re-review of the repaired amendment 5: the uncommitted changes to /home/rezas/ScholarChain/.claude/hooks/guard-dangerous.sh, /home/rezas/ScholarChain/.claude/hooks/test-hooks.sh, /home/rezas/ScholarChain/CLAUDE.md, and /home/rezas/ScholarChain/docs/agents.md, checked against human rulings 1-8 and findings C1-C3 and M1-M2.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I have no shell. I used only Read, Grep, and Glob: I read guard-dangerous.sh in full, test-hooks.sh lines 25-304, and CLAUDE.md lines 66-79; I grepped for the removed machinery, counted `^g ` cases, and grepped docs/agent-runs for the committed regex.
TEST RESULTS: The only evidence is factory-engineer's report: `bash .claude/hooks/test-hooks.sh` gave "RESULT: 266 passed, 0 failed, 266 total", and validate-agent-files.sh gave "RESULT: PASS". That shows the listed cases pass. It does not support the change as complete, for two reasons. First, the suite has no case for the two bypasses in C-R1 below. Second, the fail-before check against HEAD was never run because a hook blocked it, so none of the new tests has shown it would fail on the old hook. The one continuation test (test-hooks.sh:291) also passes with the continuation code removed, because the newline-joined `$norm` segments catch `--force` anyway. I could not check the baseline of 136 because I cannot run git. The current count of 208 `^g ` cases is verified.
VALIDATION RESULTS:
VERDICT: REQUEST_CHANGES

Work-order checks:
1. Secret regex and removed machinery: PASS. guard-dangerous.sh:321 matches character for character the removed line quoted in /home/rezas/ScholarChain/docs/agent-runs/phase-04/agent-report.md:183, which is the committed HEAD line. Grep finds no `key_re`, `strip_prose`, `env_runner_re`, `secret_block`, or `env_re` anywhere under .claude/.
2. Newline segmenting: FAIL, see C-R1. Bare LF, CR, and CRLF are split correctly (guard-dangerous.sh:64, :67, :72, :252). Tab becomes a space. Vertical tab, form feed, and NBSP are not shell blanks: bash does not split commands on them, so `<VT>set` runs a command literally named `\vset` and nothing is dumped. I found no bypass through other whitespace. The bypass is through the line-continuation rewrite.
3. Narrowing (a): PASS. bash parses `set` followed by optional spaces and `(` only as a function definition, or rejects it as a syntax error. `set "("` and `set \(` set positional parameters and print nothing. With newlines kept, the sed at :251 works line by line, so `set\n(true)` still leaves a bare `set` segment. I could not build an environment dump that gets through the rewrite.
4. Tests: PASS for presence and expectations. Every case listed in step 1 is at test-hooks.sh:196-213 and :235-296 with the stated exit codes, and the count is now 208. The gaps are covered in m-R3.
5. m2 and m3 wording: they leave no permitted route to a secret, because CLAUDE.md:69 still forbids every read. Two wording issues are below (m-R1, m-R2).
6. Section 9 and the hook header: they describe the code, except the continuation claim (see C-R1). I could not confirm that `.claude/settings.json` is unchanged; I rely on the owner's `git diff --quiet` output of 0.

Findings, grouped by owner. All belong to factory-engineer (`.claude/hooks/**`, CLAUDE.md, and docs/agents.md are constitutional).

C-R1 (critical). /home/rezas/ScholarChain/.claude/hooks/guard-dangerous.sh:62-63. The backslash-newline rewrite joins lines that bash does not join, so a two-line environment dump is judged as one segment.
- Code: `nl_src="${nl_src//$'\\\n'/ }"` replaces every backslash that comes right before LF, with no check for context.
- Failure input A, two lines: `echo \\` then `printenv`. Also `echo \\` then `set`, `env`, or `export -p`.
  - Trace: the substring backslash+LF is replaced, which gives `echo \ printenv`. `nl_norm` and `norm` both become `echo printenv`, a single segment whose first word is `echo`. The env loop at :253-304 never sees `printenv`, and no other rule matches, so the hook exits 0.
  - What bash does: `\\` is an escaped literal backslash, so the newline ends the command and line 2 runs `printenv`. The full environment is printed.
- Failure input B, two lines: `true #\` then `printenv`. Also `true # \` then `set`.
  - Trace: the input becomes `true # printenv`, a single segment whose first word is `true`. The hook exits 0.
  - What bash does: a backslash inside a comment is not a line continuation, so line 2 runs.
- The same holds for CRLF through :62.
- Impact: tokens and AWS keys in the inherited environment are printed into the transcript. Only the permission prompt stands in the way, because the prefix deny rules match only the leading form. This is not a regression from HEAD, which joined every newline. It does leave ruling 3 unmet, and the work order classes such an input as critical.
- Other places with the same claim:
  - The header comment (:58-61).
  - The docs/agents.md section 9 bullet "A backslash directly before a line break is a shell line continuation and joins the lines".
  Both are wrong for an escaped backslash and for comments, and the same is likely true for a backslash-newline inside single quotes.
- Suggested direction (the owner decides): also check segments split at every LF with no continuation join, and accept over-blocking such as `env FOO=1 \` followed by `sbt check`. Or join only when the run of backslashes is odd and the line has no `#` comment. In either case, add must-block tests for inputs A and B.

M-R1 (major; an old gap, not a regression, in the env loop this amendment changed). /home/rezas/ScholarChain/.claude/hooks/guard-dangerous.sh:257-303. The loop judges only the first word after a fixed prefix list (:259), so ordinary non-obfuscated shell gets an environment dump through. I traced each input below to exit 0:
- Shell keywords and operators:
  - `if true; then printenv; fi`: the segment is ` then printenv`, so the first word is `then`.
  - `! printenv`, `eval set`, `while false; do :; done; until false; do env; done`.
- A redirection before the command: `2>/dev/null printenv`. The first word is `2>/dev/null`, and `##*/` turns it into `null`.
- An option on a prefix word: `command -p printenv`, `nice -n 5 printenv`, `time -p env`. The prefix skip stops at the option.
- Output redirected to a file:
  - `set > /tmp/e`: `rest` is not empty, so `set` is not blocked.
  - `set 2>&1`: `&` splits it, leaving `set 2>`, and `rest` is not empty.
  - `env > /tmp/e`: `>` counts as a command word.
  - A later `cat /tmp/e` then shows the output.
- Impact: the same as M2. The only layer left is the permission prompt.
- Precedent: the human chose to close M2, which is the same class. These need a fix (for example, skip shell keywords, `!`, `eval`, redirection words, and the options of prefix words, and treat a redirection-only `rest` as empty) or need KNOWN-GAP tests.

m-R1 (minor). /home/rezas/ScholarChain/CLAUDE.md:74, m2 wording.
- The text "secret or credential files (the paths the secret-material rule above and the `.claude/settings.json` deny rules cover)" can be read as an exhaustive definition. That conflicts with CLAUDE.md:69: "an unlisted credential location is still forbidden by this law even when no rule catches it".
- CLAUDE.md also has no rule named "secret-material rule". That is the name of the hook's rule, so "above" points nowhere exact.
- No permitted route opens, because :69 still forbids the read. A failure input would be an agent that Reads an uncovered credential file, such as `~/.config/<tool>/token`, after some other block, on the theory that the exception excluded only covered paths.
- The text follows ruling 5 closely, so the human decides. One possible fix: "including, but not limited to, the paths ... (`guard-dangerous.sh` secret-material rule, `.claude/settings.json` deny rules)".

m-R2 (minor). /home/rezas/ScholarChain/CLAUDE.md:76, m3 wording.
- The parent clause allows "tools as they exist in the working tree". The example list still says "an owner's committed scripts".
- So it is unclear whether an uncommitted owner script that writes its documented outputs is exempt. The owner already flagged this as risk 2.
- Impact: agents can read the edit rule in two ways.

m-R3 (minor). /home/rezas/ScholarChain/.claude/hooks/test-hooks.sh:282-296, test power.
- The continuation behaviour at guard-dangerous.sh:62-63 has no test that would fail if the code were removed or broken. There is no allow-direction case such as `env FOO=1 \` followed by `sbt check` with exit 0, and no case for an escaped backslash or a comment.
- The newline tests have never been shown to fail on the HEAD hook (step 1, command 8, was blocked).
- Impact: a broken continuation join would go undetected. That is how C-R1 got through.

Ownership violations: none found. All four changed files are factory-engineer constitutional paths.
Question, not verified by me: is `.claude/settings.json` byte-identical to HEAD? I cannot run git, so I accept the owner's observed `git diff --quiet` output of 0.
ASSUMPTIONS:
- I treated the removed line at /home/rezas/ScholarChain/docs/agent-runs/phase-04/agent-report.md:183 as the committed HEAD regex. I could not read git objects directly.
- My bash behaviour traces come from bash's documented parsing rules: escaped backslashes, comments, the blank characters bash splits words on, and function-definition syntax. I did not execute anything.
- I took the git diff in the step 1 report as the complete change set.
RISKS:
- The step 1 report discloses an edit-rule incident: a scratch file written with shell redirection. No repository file was affected. It is recorded here for the human gate.
- After ruling 1, harmless commands that only mention a `.key` or `.env` name stay blocked by design. Searches for that text must go through Read, Grep, or Glob.
- Assumption 1 in step 1 (the newline-joined segments are also checked) only adds blocks. I found no exemption that it could weaken.
MANUAL ACTION REQUIRED:
- Human: decide how to fix C-R1 and whether M-R1 is fixed or recorded as KNOWN-GAP. Rule on the m-R1 and m-R2 wording. Ratification waits until C-R1 is repaired and re-reviewed.
- After repair: run the fail-before check of the new newline tests against the HEAD hook. It needs human authorization, because the hook blocks the comparison command.
BLOCKED-ON OWNER: factory-engineer
BLOCKED-ON EVIDENCE: C-R1 (guard-dangerous.sh:62-63): the two-line inputs `echo \\` then `printenv`, and `true #\` then `printenv`, exit 0 and dump the environment. M-R1 (guard-dangerous.sh:257-303): `if true; then printenv; fi`, `2>/dev/null printenv`, `command -p printenv`, and `set > /tmp/e` exit 0. m-R1 (CLAUDE.md:74), m-R2 (CLAUDE.md:76), m-R3 (test-hooks.sh:282-296).
NEXT GATE: factory-engineer repair round (Phase 4 repair 02, after the human rules), then a code-reviewer re-review, then human ratification and session restart.

# Repair 02: code-reviewer final report, 2026-11-14

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 4, repair 02, step 2. Adversarial read-only review of the repair-02 changes (C-R1, M-R1, m-R1, m-R2, ruling 5 tests). I edited no file.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none. I have no shell. I used Read on /home/rezas/ScholarChain/.claude/hooks/guard-dangerous.sh (full file), and Grep on /home/rezas/ScholarChain/CLAUDE.md, /home/rezas/ScholarChain/docs/agents.md and /home/rezas/ScholarChain/.claude/hooks/test-hooks.sh. Every failure input below was traced by hand through the current hook code. None was executed.
TEST RESULTS: The evidence is the owner's observed output: test-hooks.sh "RESULT: 308 passed, 0 failed, 308 total" with rc=0, validate-agent-files.sh "RESULT: PASS", and bash -n rc=0 on both hooks. The HEAD count of 194 was not re-run in this repair; it comes from the earlier observed baseline. The new tests were not run against the HEAD hook, which ruling 6 allows. This evidence shows the listed cases pass. It does not cover the bypasses below, because no test exercises them. The change touches no Scala or build source, so sbt check is not required.

VALIDATION RESULTS:
VERDICT: REQUEST_CHANGES. There are critical findings in the new M-R1 code, so ruling 7 (step 3) is triggered.

Findings, all owned by factory-engineer (it owns every changed file under docs/agents.md section 3):

CR-1 (critical; in the new M-R1 code). /home/rezas/ScholarChain/.claude/hooks/guard-dangerous.sh:299-309, the option-argument table at :303-308. An option that takes a separate argument but is not in the table leaves that argument to be read as the command word. Ruling 2 requires skipping "the options and numeric or plain arguments" of these prefix words, including stdbuf.
- Failure input: `stdbuf --output L printenv`. Also `bash -c 'stdbuf --output L printenv'`.
- Trace:
  - The words are stdbuf, --output, l, printenv.
  - stdbuf matches prefix_re. `--output` is skipped as an option word, but `stdbuf:--output` is not in the case table, so its argument `l` is not skipped.
  - The inner loop stops at `l`. The outer loop breaks because `l` is not a prefix, reserved word, assignment, or redirection.
  - So first=`l`, no rule matches, and the hook exits 0.
- What bash does: GNU stdbuf accepts `--output MODE` with the mode as a separate word, so printenv runs and prints the inherited environment (tokens, AWS keys) into the transcript.
- HEAD did not block this either, but ruling 2 requires it blocked. No KNOWN-GAP test records it.
- The same table also lacks sudo's long forms. For example, `sudo --user root printenv` treats `root` as the command. The owner listed that one as RISK 1. Section 9 nevertheless says the arguments of "options that take one" are skipped and that no ruling case is a KNOWN-GAP.

CR-2 (critical; in the new M-R1 redirection and argument logic, with the root cause in the shared quote-to-space normalization at :61 and :72). /home/rezas/ScholarChain/.claude/hooks/guard-dangerous.sh:340-348, together with skip_prefix :313-314. Quotes and backslashes become spaces, so a quoted or escaped file word that contains a space becomes two words. Only the first is skipped as the redirection's file, and the second stays in `rest` or becomes the command word.
- Failure inputs:
  - `set > "/tmp/a b"`. Trace: the words become set, >, /tmp/a, b, so rest=[b] is not empty and set is not blocked. Exit 0.
  - `env > "/tmp/a b"`. rest=[b] counts as a command (has_cmd=1). Exit 0.
  - `export > "/tmp/a b"`. Exit 0.
  - `> "/tmp/a b" printenv`. The command word becomes `b`. Exit 0.
  - `set > /tmp/a\ b`. Same result.
- What bash does: the whole environment (for set, all shell variables as well) is written to the file, and a later `cat "/tmp/a b"` shows it.
- Ruling 2 says to ignore redirection tokens and their file words, so `set > /tmp/e` counts as a bare set. This is the same form with a quoted file name.
- A pre-existing case with the same root cause is outside the new code: `FOO="1" printenv` normalizes to `foo= 1 printenv`, so the command word is `1`. `env FOO="1"` is missed in the same way. HEAD missed both too.

MA-1 (major; in the new M-R1 code). guard-dangerous.sh:304. sudo option letters are matched after lowercasing, which folds argument-free options into options that take an argument.
- Failure input: `sudo -P printenv`. -P preserves the group vector and takes no argument. Trace: `-P` is lowercased to `-p`, which matches `sudo:-p` (prompt), so `printenv` is consumed as the prompt argument. i reaches the end of the words and the hook exits 0.
- What bash does: printenv runs as root.
- Impact: this is lower than CR-1 because sudo resets the environment by default (env_reset) and usually needs a password. Unless sudoers keeps variables or allows NOPASSWD, the agent's tokens are normally not printed.
- The same folding applies to any argument-free uppercase sudo option whose lowercase form is in the table.

MA-2 (major; an old gap in the env loop that M-R1 changed, not introduced by M-R1 code). guard-dangerous.sh:339. A redirection attached to the command word is not separated from it.
- Failure inputs:
  - `printenv>/tmp/e` gives first=`e`, through `##*/`.
  - `printenv>x` gives first=`printenv>x`.
  - `set>/tmp/e` and `env>/tmp/e` behave the same way.
  - All exit 0.
- What bash does: these are ordinary shell forms that dump the environment to a file.
- HEAD also missed them. They are not among the forms ruling 2 lists, so they are major, not critical. The fix is to split them out or record them as KNOWN-GAP tests.

MA-3 (major; old, outside M-R1). guard-dangerous.sh:351-364. `env` used as a prefix is never followed through.
- Failure input: `env printenv`, and `env FOO=1 env`. Trace: first=env and has_cmd=1, so the hook exits 0 and printenv is never judged.
- What bash does: printenv runs and the environment is printed.
- HEAD also missed this, and ruling 2 does not list env as a prefix word. It is not recorded as a KNOWN-GAP, and the owner's RISK list does not mention it.

mi-1 (minor; amendment 5 sh -c code, not M-R1). guard-dangerous.sh:330-335. Shell option words that take an argument stop the -c search.
- Failure input: `bash -o posix -c printenv`. The loop stops at `posix`, so first=`bash` and the hook exits 0.
- A KNOWN-GAP test or a fix is needed.

mi-2 (minor; wording). /home/rezas/ScholarChain/docs/agents.md:266, the section 9 "Environment-dump command word" bullet, and guard-dangerous.sh:285-287.
- The text says the hook skips "the argument of options that take one". The implementation only knows a fixed short table, so CR-1 and MA-1 contradict the claim.
- "No case from the repair 02 ruling is a KNOWN-GAP" is true only for the inputs the ruling lists by name.
- The section should say the option table is fixed and list what is excluded: long options outside the table, quoted file words with spaces, redirections attached to the command word, and env as a prefix.

Checks that passed:
1. C-R1 is closed.
   - :72 builds nl_norm straight from $cmd: `tr '\t\r' ' \n'`, and backslashes become spaces. No `nl_src` join remains.
   - Every LF and every CR splits a segment, and the joined $norm segments only add blocks.
   - I found no line-break form that hides the next line: odd or even backslash runs, `#\`, CRLF, a lone CR, or a backslash inside quotes. Bash treats only LF as a command separator, and both LF and CR split here.
   - The ruling 5 tests are present (test-hooks.sh, repair 02 ruling 5 block).
2. M-R1: every input the ruling lists by name traces to a block, and the must-allow cases I traced exit 0: `if [ -f build.sbt ]; then sbt check; fi`, `command -v sbt`, `/usr/bin/env python3 ...`, `while read ...; done < file.txt`, `2>/dev/null ls`, and `set -e`. I found no regression against HEAD. The new skipping only acts where HEAD's command word was a prefix, option, reserved word, or redirection, which HEAD never blocked. Removing redirection words from `rest` can only add blocks.
3. m-R1: CLAUDE.md:74 says "include, but are not limited to" and quotes the sentence about unlisted credential locations. This is precise.
4. m-R2: CLAUDE.md:76 reads "an owner's scripts as they exist in the working tree, run for their documented purpose". This is precise.
5. The section 9 newline bullet and hook header :8-18 and :62-71 match the newline behaviour that is implemented, including the accepted over-block.
6. Secret-material regex: guard-dangerous.sh:392 lies outside every hunk of the pasted HEAD diff (the hunks start at old lines 5, 49, 221, and 259). I could not byte-compare it against HEAD without a shell.
7. .claude/settings.json is unchanged. The session-start git status lists only the four changed files, and the owner observed `git diff --quiet` rc=0.
8. The counts went up, from 194 (HEAD, not re-run) through 266 to 308.
9. Ownership: all four changed files are owned by factory-engineer. There is no ownership violation.

ASSUMPTIONS:
1. I read the work order's criterion literally: "a real environment dump that the rulings require blocked" includes forms covered by ruling 2's general rule ("skip the option words and their argument", "ignore redirection tokens and their file words"), not only the inputs it lists by name. Under a narrower reading limited to those listed inputs, CR-1 and CR-2 would be major and ruling 7 would not trigger. The human decides which reading applies.
2. That GNU stdbuf accepts `--output L` with a separate argument, and that sudo -P takes no argument, is general tool knowledge. I did not run either tool.
RISKS:
1. Ruling 7 reverts all M-R1 code to the repair-01 state. That also removes the protections that work (every listed must-block case), and every M-R1 input becomes a KNOWN-GAP test that exits 0. This is the human's pre-declared consequence, recorded here so the trade-off is visible.
2. Whichever way it is resolved, the hook remains a heuristic word scan. The permission prompt and the leading-form deny rules are the second layer.
MANUAL ACTION REQUIRED: The human chooses between applying ruling 7 as pre-declared (step 3, factory-engineer) and re-ruling given assumption 1. After that, the human ratifies, commits, and restarts the session.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Repair 02 step 3 (ruling 7 fallback, factory-engineer), because CR-1 and CR-2 are critical findings in the new M-R1 code. Then human ratification. Per the work order, no further review follows.

---

## Session B: code-reviewer final report, 2026-11-14

I'm requesting changes. Most of Session B holds up: nine real MapReduce jobs, pairs counted exactly, bounded blocking, no shared mutable state, no new AWS or LLM dependency, and a dry-run-only EMR script. But three parts of the Phase 4 gate fail. The DBLP reader mishandles record boundaries, a single bad input can abort J02 or J03, and one shipped feature hides missing data as a zero.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 4, Session B, step 6: adversarial read-only review of every Session B change (steps 1, 2, 3d, 3e, 3f, 4, 5; steps 3a to 3c did not run)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only)
TEST RESULTS:
- The latest evidence is step 4's final sbt check, quoted verbatim. Passed: entityResolution 78, core 137, hadoop 49, tests 36. Total 300, 0 failed. verifyHadoopClasspath and verifyPlatformPin OK. The test-run marker was updated.
- Only scripts/** changed after that run (step 5), and sbt check does not cover scripts, so the evidence matches the current Scala and build tree.
- The green result includes 8 MUnit .fail tests that stand for open production defects D1 to D6. So the evidence proves the defects exist; it does not show the change is correct.
- Step 3f quotes its pipeline output as trimmed excerpts and summary tables, not verbatim (see m9).
- Step 5: bash -n and the dry run were observed with exit 0. Shellcheck was not installed.

VALIDATION RESULTS:
VERDICT: REQUEST_CHANGES

Gate checklist (verified in files):
- At least two real MapReduce jobs: PASS. J01 to J09 each set InputFormat, Mapper, Reducer and Partitioner through org.apache.hadoop.mapreduce.Job (JobSupport.scala:97-129). J01, J04 and J06 also have combiners. None is a collection operation dressed up as MapReduce.
- DBLP record boundaries: FAIL (M1, M2, M3).
- Pair generation for 1, 2, 3, 5 and 120 authors: PASS (PairExpansionSuite.scala:42-89). Pairs are in canonical order and the J08 reducer checks the n(n-1)/2 count (TeamJobs.scala:369-383).
- Counters and reject outputs visible: PASS, except that a reject excerpt can crash the job (M4).
- Repeated runs equivalent: PASS on the 16 MB prefix. FAIL in general, because J01 output depends on split size for comment, CDATA and self-closing input (M1, M2), against the JOBS.md:24 claim.
- Provenance on sample results: PASS, with one gap (m6).
- Adversarial cases exist: PASS (tests/adversarial, 9 suites).
- Purity and no reimplementation: blocking and feature logic lives only in entityResolution. J02 does reimplement some identifier parsing (m5). The hadoop classpath is unchanged; the only build.sbt change is parallelExecution.
- Configuration: the step 2 keys are validated. Remaining constants: the 16 MiB DBLP record limit (disclosed), the reject length limits (disclosed, schema constants), and the local task maxima (Q2).
- Oversize and giant-team bounds: the J03 and J05 reducers stop buffering at maxSplitInputSize. J04 and J06 cap a block at maxBlockSize. The J08 reducer streams pairs, and maxPairExpansionPerWork bounds their count. Gap: the J07 per-work buffer has no bound (m4).
- Output paths: <outputRoot>/snapshot=dblp-<snap>/run=<hex>/... A job is skipped when _SUCCESS exists. A partial output directory stops the run and nothing is deleted (JobSupport.scala:136-147). Caveat in m3.
- Mutable shared state: none found. All task state is created in setup; the remaining vars are local to a method or reader.
- EMR script: no AWS call (a shadowing aws() function at line 89), no credential read, dry-run is the only mode (line 161). Integers are checked against a regex before arithmetic (lines 133, 146). Cost assumptions A1 to A9 are printed. One finding (m10).

=== hadoop-engineer ===
M1 (major) DblpInput.scala:179-198. nextKeyValue treats any `<type` byte sequence as a record start, even inside a comment or CDATA section (D1).
  Failure input: `<!-- <article key="x/y/Z"><title>T</title></article> -->`. A CDATA section containing `<article ` produces a phantom record when a split starts inside it.
  Impact: invented DBLP works and teams, and J01 output changes with split size, which breaks the record-boundary and determinism gate items.
  Evidence: DblpAdversarialXmlSuite.scala:151 and :172 (.fail).
M2 (major) DblpInput.scala:211-217. A record is treated as self-closing only when `/` comes straight after the element name (D2).
  Failure input: `<article key="a/b/C"/>` followed by a normal record.
  Impact: the next record is swallowed, and whether it is swallowed depends on split size.
  Evidence: DblpAdversarialXmlSuite.scala:198.
M3 (major) DblpInput.scala:209 and 224-227. The end tag must match `</name>` byte for byte (D3).
  Failure input: `</article >`, which is legal XML.
  Impact: following records are merged into one malformed record (1 record read instead of 3). If the end tag never matches, the reader keeps scanning to the end of the input or split; past 16 MiB it marks the record tooLarge and stops buffering, but it still consumes everything after it.
  Evidence: DblpAdversarialXmlSuite.scala:220.
M4 (major) IO.scala:120. The excerpt is cut to 256 code points, but Validators.scala:704 checks 256 UTF-16 chars. Rejects.json (IO.scala:127-133) then throws (D5).
  Failure input: a malformed OpenAlex line of more than 128 supplementary-plane characters, such as emoji.
  Impact: J02 aborts with "Hadoop job failed", so one bad line stops the whole pipeline.
  Same family: at IO.scala:95, `.take(max - 3)` on a code-point-cut string can split a surrogate pair in `detail`.
  Evidence: UnicodeAdversarialSuite.scala:199 and :221.
M5 (major; shared with domain-engineer) ExactIdentifierJobs.scala:138-139. J03 throws on a key BlockingKey.parse cannot read, instead of writing a reject. The same throw-instead-of-reject pattern appears at BlockingJobs.scala:87-89 and 134-135 and ExactIdentifierJobs.scala:280-281 (D6).
  Failure input: a DBLP ee such as `https://doi.org/10.5555/uni<U+2003>space`.
  Impact: J03 fails and the run stops.
  Evidence: UnicodeAdversarialSuite.scala:255.
m1 (minor) DblpExtract.scala:200. Titles.normalize gets a title that is already entity-decoded, so escaped `&lt; &gt;` text is stripped as markup (D4).
  Failure input: `Is P &lt; NP or P &gt; NP?` gives normalizedTitle `is p np`.
  Impact: normalizedTitle loses words, which changes WT and WF blocking keys and costs recall. The original title is kept. The fix may sit in Titles instead (entity-resolution-engineer).
  Evidence: DblpAdversarialXmlSuite.scala:245.
m2 (minor) JOBS.md:120 and EntityRefs.scala:128-129 say a giant-team mention's "coauthor feature is then missing, never zero". This is false for shared_coauthor_count (see E1). Correct the text when E1 is fixed.
m3 (minor) LocalBoundedPipeline.scala:76 and JobSupport.scala:141. --code-version is free text (the run used `305bdb6-worktree`), and a job whose output has _SUCCESS is skipped.
  Failure: change job code in the dirty tree, then rerun with the same arguments. Every job is skipped and stale output is reported under a run ID that claims to identify the code.
  Impact: the run ID does not reliably identify the code that produced the output. Step 3f's final report was reprinted from skipped jobs after later code edits (an OutputDigest fix).
  Fix direction: derive the code version from the tree, or refuse a dirty tree.
m4 (minor) TeamJobs.scala:160-163. The J07 reducer reads every value for one work ID into memory. Neither giantTeamThreshold nor maxPairExpansionPerWork limits that.
  Failure input: many DBLP records sharing one (erroneous) DOI, or one record with thousands of authors (up to the 16 MiB record limit).
  Impact: reducer memory has no bound from policy. This is the one reducer group the giant-team policy does not cover.
m5 (minor) SourceNormalizers.scala:125 strips ORCID URL prefixes with its own regex, and SourceNormalizers.scala:94-96 and 181 parse OpenAlex work IDs locally. The step 1 functions Identifiers.orcid, openAlexWork and openAlexAuthor already do this (DblpExtract correctly uses Identifiers.doi and arxiv).
  Impact: the two normalizations can drift apart. This is outside blocking and feature logic, but it goes against the intent of decision 2. KeysAndPartitionsSuite does not catch it.
m6 (minor) EntityRefs.scala:222-229. MatchCandidate provenance carries policyVersion er-v1 but no feature-set version: modelVersion is None and mf-v1 is absent.
  Impact: the meaning of a candidate's feature map can be traced only through run-manifest.json, not the record itself. This weakens the provenance law ("policy or model version").
m7 (minor, process) Step 3f disclosed that it edited KeysAndPartitionsSuite.scala with sed and deleted its own untracked SpikeSuite with rm. The sed edit breaks the CLAUDE.md edit rule and must be recorded at the human gate. Stale output remains in modules/hadoop/target/test-reports/TEST-scholarchain.hadoop.SpikeSuite.xml (build output, harmless).
m8 (minor, docs) TeamJobs.scala:245 Scaladoc says the J08 value is `positionA\tpositionB\tjson`. The code (line 283) and JOBS.md:172 use `<n>\t<lo>\t<hi>\t<json>`.
m9 (minor, process) Work order item 7 asks for the pipeline output quoted verbatim. Step 3f gives the counters as a summary table and the digest listing "trimmed". Supply the full captured pipeline output for the human gate.

=== entity-resolution-engineer ===
E1 (major) MatchFeatures.scala:117. `"shared_coauthor_count" -> Some(sharedCoauthorCount.toDouble)` is always emitted, even when either coauthor set is empty. Similarity.jaccard (Similarity.scala:52-54) correctly returns None in that case, so coauthor_jaccard is left out but the count shows 0.0.
  Failure input: any pair where one side is a giant-team mention (EntityRefs.scala:154-167 sends no coauthors), a source author profile (EntityRefs.scala:199), or a single-author mention.
  Impact: missing data looks like "no shared coauthors", which is evidence against a match in Phase 5. That is hidden uncertainty. It contradicts the step 1 contract ("left out of the map, never set to 0") and JOBS.md:120. It is already written into the roughly 4.96M J06 candidates.
  Test gap: MatchFeaturesSuite.scala:111 checks that coauthor_jaccard is absent but never checks shared_coauthor_count, so the suite passes on the broken behaviour.

=== domain-engineer ===
D1 (major; part of M5) StableIds.scala:48. `DoiWorkId = raw"doi:10\.\d{4,9}/\S+"`. Java's `\S` (without UNICODE_CHARACTER_CLASS) matches U+2003 and other Unicode spaces, so a work ID containing whitespace passes core validation.
  Impact: core accepts identifiers that downstream key parsing rejects.

=== build-engineer ===
B1 (minor; needs a human ruling) build.sbt:80-93. `Test / parallelExecution := false` does not isolate projects from each other. The step 3e output shows core and entityResolution suites interleaving in one JVM. The hadoop project (build.sbt:95-105) is not forked either. StableIdsSuite.scala:106 still sets the JVM-wide default locale while other projects' suites run.
  Impact: the 3e work order's goal is not met, so tests can fail intermittently.
  Separately, the comment at build.sbt:80 says entityResolution tests change the default locale. They no longer do; PuritySuite.scala:86 forbids it.
  Options are in the 3e report: fork, or Global concurrentRestrictions.

=== infra-engineer ===
I1 (minor) emr-smoke-run.sh:279-284. The DBLP, OpenAlex, Crossref and ORCID snapshot dates are written into the S3 prefixes as constants, not taken as validated parameters like the other inputs.
  Impact: the printed commands go stale silently when the snapshots change.
  The script otherwise meets item 6.

=== test-engineer ===
none. The .fail tests are each annotated with their owner, as the work order asked. The locale change in UnicodeAdversarialSuite.scala:136-140 is restored in a finally block and runs in the forked tests JVM with suites run one at a time (BuildPolicy.scala:74-76).

Questions (not verified, so not findings):
Q1. Steps 1, 2 and 3f each made and then reverted temporary mutation edits. The reports do not say which tool did this. If it was not Edit or Write, each is an edit-rule incident.
Q2. Pipeline.scala:123-124 hardcodes the local runner's task maxima at 2. Should this count as a hardcoded parallelism value under the no-hardcoding rule, or is it a local-runner detail?
Q3. J07 keeps the DBLP record with the smallest key for a shared DOI and drops the others' teams as DUPLICATE_RECORD rejects (TeamJobs.scala:183-193). The drop is visible, but it is a merge decision at work level. Does the human accept it for Phase 4?

Ownership: no violations found. Each changed path matches its owner's report: modules/entity-resolution, config plus modules/core, build.sbt, modules/hadoop, tests, and scripts. Under docs/agent-runs/phase-04, the prompt.md, human-gate.md, commit.txt and repair-03.md changes are human-owned. agent-report.md is the orchestrator's.

Build and test code (law 6): the build.sbt change is limited to parallelExecution. Test code writes only under modules/hadoop/target/test-work and tests/target/adversarial-work (TestSupport.scala:20, AdversarialSupport.scala:61). The Hadoop tmp directory sits under the output root. No process execution, network, cloud, credential or .claude/** access was found in the tests.

ASSUMPTIONS:
- The git status at session start is the full change set. I did not diff it against 305bdb6, because I have no shell.
- D1 to D6 were confirmed by reading the code paths named above. I did not run the tests; I rely on the observed .fail evidence quoted in step 4.
- Severities: anything that breaks a spec Phase 4 gate item, aborts a job on a single input, or hides uncertainty in records already written is major.

RISKS:
- The 16 MB prefix contains none of the D1 to D3 or D5 patterns, so the step 3f run is not affected. The full DBLP file (Phase 12) has not been checked for them.
- J06 writes about 860 MB per run (PROVISIONAL maxBlockSize 200). Phase 5 must deduplicate across J04 and J06.
- The giant-team path and the data record type are exercised only on fixtures (largest real team: 62).
- No cluster-mode Hadoop driver exists, so the EMR Hadoop step cannot run as printed (Phase 12, hadoop-engineer).
- The carried hadoop-classpath risk (Phase 5 portion) stays open.

MANUAL ACTION REQUIRED:
- Human: record the step 3f edit-rule incident (m7) and rule on Q1 to Q3 and B1.
- Human: route the findings below.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: orchestrator to human, then a repair round.
- Order: domain-engineer (D1), then entity-resolution-engineer (E1, and optionally m1 through Titles), then hadoop-engineer (M1 to M5, m1 to m9).
- build-engineer (B1) only after the human rules on it. infra-engineer (I1).
- Each owner re-runs sbt check and quotes it verbatim. The D1 to D6 tests flip from .fail to normal (test-engineer). Then code-reviewer re-reviews.
```

## Repair 04: code-reviewer final report, 2026-11-15

````text
I'm approving repair 04. Every Session B finding is fixed and backed by tests, and the latest `sbt check` (step 6b) passed after the last source change. No critical or major finding remains. I found eight minor findings and have four open questions; the minor findings can be routed as follow-ups. One of them (H1) is the boundary input you asked me to construct: it does not break split-size independence, but it does let one record swallow the records after it.

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 4, repair 04, step 7. Read-only adversarial review of the steps 1 to 6b changes against the Session B findings and the human rulings, including the step 4a check that only the run ID is masked in the two-attempt test and that rawHash does not depend on the attempt.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none (Read, Grep and Glob only)
TEST RESULTS:
- Latest evidence is the step 6b `sbt check`, exit 0: hadoop 81/81, tests 60/60, core 141/141, entityResolution 84/84, 366 in total with 0 failed. verifyHadoopClasspath and verifyPlatformPin were OK, and markTestRun ran.
- No source file changed after that run. Step 6b only removed `.fail` markers under tests/**.
- No `.fail` test remains under tests/**. Grep finds only stale comment text (see T1).
- Pipeline evidence: step 4c ran the local bounded pipeline as two attempts, both exit 0. Counters were identical and only the outputs that carry a run ID differed. Step 4 showed refusal of a rerun into the same root (exit 1).
- The `scripts/emr-smoke-run.sh` change (step 5) is outside `sbt check`. Its evidence is `bash -n` and four dry runs, all quoted. shellcheck was not run.
- The quoted `sbt check` outputs are filtered excerpts. Each report names its full log path in the scratchpad.
- The evidence supports the change.

VALIDATION RESULTS:
VERDICT: APPROVE

Work order checks (verified in files):

1. **Findings fixed, each with a test that fails on the old code:**
   - D1: fixed, StableIds.scala:55-57. Tests failed before the fix (step 1).
   - E1 and m2: fixed, MatchFeatures.scala:278 and the contract at :168-215. The edit-tool mutations in step 2 made the new tests fail. The doc corrections are at EntityRefs.scala:127-131 and JOBS.md:121.
   - m1: fixed, Titles allowlist (step 2, with mutation proof).
   - M1, M2, M3: fixed by the DblpScanner and DblpSplitPlanner rewrite (DblpInput.scala:150-448). Step 4 mutations A to D made the tests fail.
   - M4: fixed, IO.scala:169-185, including the step 6a fix for cluster boundaries. Mutation E (step 4) and the step 6a mutation made the tests fail.
   - M5: J04 and J06 are fixed with mutation proof F. J03 and J05 have only partial evidence (H4).
   - m3 and ruling 10: fixed, Pipeline.scala:157-170 and 224-340, JobSupport.scala:148-156, LocalBoundedPipeline.scala:195-211. Mutations J and K made the tests fail.
   - m4: fixed, J07 secondary sort (TeamJobs.scala:106-117, 201-216); mutation G.
   - m5: fixed; mutation H.
   - m6: fixed, EntityRefs.scala:227-234; mutation I.
   - m8 (documentation) and m7 (human-recorded incident): done. m9 is the human's job at the gate (ruling 9).
   - B1: fixed, build.sbt:86-87 and 94-95, verified with `show`.
   - I1: fixed, emr-smoke-run.sh:165-174. No date constants remain except log text at line 339.
   - rawHash defect: fixed (RawText, IO.scala:96-148). Step 4c mutations A, B, C and E made the tests fail.
   - Ruling 4 and ruling 7 configuration keys: wired (Pipeline.scala:134-143, Settings.scala:71/112).
   - The feature-set version is now mf-v2. Hadoop tests assert against `MatchFeatures.FeatureSetVersion`, not a literal.
2. **DBLP reader split-size independence: holds.**
   - The planner and the readers use the same lexer from byte 0.
   - Each boundary moves to an offset that the whole-file scan returned, including the offset of the record that ends an unterminated one.
   - So every reader starts in the same state the whole-file scanner had at that offset.
   - Inputs I tried that were all handled the same at every split size:
     - a comment containing a record, and `--->` endings;
     - CDATA containing `<article ` and a `]]]>` ending;
     - PIs containing quotes;
     - a DOCTYPE internal subset holding quotes, comments and PIs;
     - attribute values containing `>`, `/>` or a trailing `/`;
     - end tags with whitespace, and `</articles>`;
     - an entity or character reference inside a tag name.
   - Inputs that give wrong records, though still the same at every split size: H1 and H2.
3. **No job aborts on one bad input:** holds for input data.
   - The throws that remain are internal invariants: the J01 and J02 reducers' "bad raw field" check, the J07 and J08 sequence checks, and the reject fallback failing.
   - Normalizer and parser exceptions are caught as NonFatal, which leaves Q1 open.
4. **Missing features are distinguishable from zero:** the feature map holds throughout. The one gap is the score field (D1-new).
5. **The run manifest prevents stale-output reporting:** holds.
   - The run root, the stage directories, each job's output directory and `run-outputs.json` are all refused if they already exist.
   - Each job's outputs are digested right after it runs, and the report refuses any output on disk that was not digested in this invocation.
   - The code digest is in the run ID.
6. **Configuration:** both keys exist with a `${?ENV}` override and a validation range. Both are wired into the pipeline. The one remaining hardcoded value is H5.
7. **Process:**
   - Every report names the tool used for each change.
   - Mutations were made and reverted with the Edit tool, and the `MUTATION` grep returns 0.
   - The one hook block (step 6, `guard-dangerous.sh` blocking a grep) was handled with the Read tool only, as the guard rule allows.
   - `chmod +x` (step 5) was ordered by the human-owned work order.
   - I found no guard workaround.

Step 4a ruling check:
- **Only the run ID is masked: yes.**
  - `maskedDigests` replaces nothing but the run ID hex (RepeatedRunsSuite.scala:244).
  - `differences` does the same (:315).
  - The `maskRawHash` helper and the `extraMask` parameters are gone.
  - The checks that each attempt's records carry their own run ID, and never the other's, are at :344-345.
- **rawHash does not depend on the attempt: yes.**
  - The hash is built only from raw source text in every place:
    - J01 strictly decoded XML (DblpExtractJob.scala:58, 117-146; DblpExtract.scala:128-141);
    - J02 source line or ORCID file (SourceNormalizeJob.scala:72-75, 144-161);
    - J07 through J01's raw-ref rows, which sort before each record's rows (TeamJobs.scala:114-117, 135-141, 226-262).
  - Rejects built from internal data carry `RawText.Absent`: IO.scala:328/362/394, ExactIdentifierJobs.scala:66/245, TeamJobs.scala:169.
  - The test at :381-394 requires non-empty, equal rawHash lists for both the J01 and J07 reject outputs. The fixture's Dup20 and Doi21 records exercise both outputs.

Findings by owning agent:

=== hadoop-engineer ===
- **H1 (minor): an unterminated attribute quote swallows the records after it.**
  - Where: DblpInput.scala:312-314 (`tagRest`), reached from :349 and :362. Inside quotes, every byte, including `<`, is ignored until the matching quote.
  - Failure input: `<article key="a/b><title>T</title></article><article key="c/d"><title>U</title></article>`. The scanner returns one truncated record and the second record never appears.
  - Impact: one malformed byte drops every record up to the next point where quote parity flips, or to end of input. The dropped records are neither records nor rejects; they only add to one reject's size. This is the same family as M2 and M3, though the input is less likely, because DBLP is DTD-valid.
  - Split-size independence is not affected: the planner sees the same thing.
  - Suggested fix: XML 1.0 forbids `<` in an attribute value, so treat a `<` inside quotes as a broken tag.
- **H2 (minor): some top-level elements vanish without a counter.**
  - Where: DblpInput.scala:346-349. A top-level start tag that is not a `<dblp>` content-model name, or that fails the delimiter check, is skipped with no reject and no counter.
  - Failure input: `<articel key="x/y/Z"><title>T</title></articel>` or `<article&#32;key="x/y/Z">...`.
  - Impact: the record disappears silently, against JOBS.md:17 ("Nothing is dropped silently"). A counter for unexpected top-level start tags (other than `dblp`) would make it visible.
- **H3 (minor): an oversize record's rawHash covers only its first bytes.**
  - Where: DblpExtract.scala:71-76 and 113-117, with DblpInput.scala:171. A RECORD_TOO_LARGE reject's rawHash hashes only the first `maxRecordBytes` bytes.
  - Failure input: two different records over 16 MiB that share their first 16 MiB.
  - Impact: they get the same rawHash. That contradicts the `core` contract, "TextHash of the complete raw record, when available" (Mentions.scala:232-233). Either omit the hash for tooLarge records or label it as a prefix hash.
- **H4 (minor): M5 evidence is incomplete for J03 and J05.**
  - The mapper-side reject paths (ExactIdentifierJobs.scala:113-122, and the same in BlockingJobs) have no test; step 6 and step 4 both disclose this.
  - The J03 and J05 reducer group rejects are tested only through test-engineer's `InjectKeysMapper` (UnparseableKeysSuite). Nobody showed those tests failing on the old throwing code.
  - Impact: against the law "a test that would fail on the old behaviour", this rests on reasoning, not observation. Supply a mutation proof (reducer throws again, UnparseableKeysSuite fails), and either test the mapper path or record it as unreachable.
- **H5 (minor): a hardcoded fallback for the record limit.**
  - Where: Settings.scala:57 and 176, DblpInput.scala:109. A job configuration missing `scholarchain.pipeline.dblp.maxRecordBytes` silently falls back to a literal 16 MiB. Other required keys fail instead (`required`, Settings.scala:157-158).
  - Impact: a duplicate of the config default that can drift from it, and a silent default on cluster jobs.

=== domain-engineer ===
- **D1-new (minor; contract): `MatchCandidate.score` is 0.0 both when its feature is missing and when it is a true zero.**
  - Where: the score is a required Double. MatchFeatures.scala:108 and 150 fall back to 0.0, written at EntityRefs.scala:252 and 270.
  - Failure input: a candidate whose name or title normalizes to empty gets score 0.0, the same as a measured Jaro-Winkler of 0.0.
  - Impact: the feature map still shows the absence and JOBS.md:104 documents it. But the score field alone hides it (item 4).
  - Options: make the field `Option[Double]` in a later schema version, or a human accepts it as documented.
- **D2 (minor): integer configuration keys accept fractions.**
  - Where: ConfigLoader.scala:254-257. `intIn` uses Typesafe `getInt`, which truncates a fraction.
  - Failure input: `SCHOLARCHAIN_PIPELINE_LOCAL_MAX_TASKS=1.5` loads as 1 with no error.
  - Disclosed in step 1, no test, and it affects every integer key.

=== test-engineer ===
- **T1 (minor, documentation): stale DEFECT comments.** UnicodeAdversarialSuite.scala:293, 298-311, 387-388 and 436-438 still describe the six step-6b tests as `.fail` tests for an open hadoop-engineer defect, which is now fixed. Disclosed in step 6b.

=== entity-resolution-engineer ===
none

=== build-engineer ===
none. B1 is confirmed in build.sbt:80-95. The comment rewrite is accurate. I accept it as part of the change; the human decides under "change nothing else".

=== infra-engineer ===
none. I1 is fixed. Carried risk, not a finding: the proposed step-02 driver contract text does not mention the new J01 `raw-refs` output (disclosed in step 5).

Ownership (law 5): no violations found. Each report changed only paths its agent owns: modules/core and config (domain-engineer), modules/entity-resolution (entity-resolution-engineer), build.sbt (build-engineer), modules/hadoop including JOBS.md (hadoop-engineer), tests/** (test-engineer), scripts/** (infra-engineer).

Build and test code (law 6):
- The build.sbt change is limited to `Test / fork` and its comment.
- Grep of all test trees for process execution, network, environment, `.claude` and AWS SDK use found only PuritySuite pattern strings, a KeysAndPartitionsSuite pattern list, and ConfigLoaderSuite.scala:310. That one is a loopback-only ServerSocket proving that URL includes make no connection; it predates repair 04 and is harmless.
- New test code writes only to scratch work directories.

Questions (not verified, so not findings):
- Q1. The normalizer guard (SourceNormalizeJob.scala:55-67) and the DBLP parser (DblpParsing.scala:131-134) catch NonFatal, which does not include StackOverflowError. Could a very deeply nested JSON line or XML record still abort J01 or J02?
- Q2. `IdFormats.NamespacedId` (StableIds.scala:65) still uses ASCII-only `\S`, so `isEntityId` accepts identifiers containing Unicode spaces (domain-engineer's open question from step 1). Does it need the D1 treatment?
- Q3. `CodeDigest` (Pipeline.scala:349-397) covers only the core, entityResolution and hadoop classes. A dependency version bump does not change the run ID. Ruling 10's no-reuse rule still prevents stale reporting. Should the run ID also cover the resolved classpath?
- Q4. In J07 (TeamJobs.scala:264-268 and 288-296), when the smallest-key record for a shared DOI has no authors, a later record that does have authors is rejected as DUPLICATE_RECORD and the work gets no team. Does the human's Q3 ruling mean to cover that case?

ASSUMPTIONS:
- The session-start git status, together with the step reports, is the full change set. I have no shell, so I could not diff.
- Mutation results and test counts come from the quoted reports. I did not run anything.
- Severities: anything that silently loses or misrepresents data only on malformed or contract-edge input that is unlikely in DTD-valid DBLP is minor. Anything that breaks a gate item on realistic input would be major.

RISKS:
- DblpSplitPlanner reads each multi-split uncompressed file once in the driver. Full DBLP (Phase 12) costs one extra full sequential read.
- `\X` follows the JDK's Unicode version (JDK 17: Unicode 13).
- RepeatedRunsSuite takes about 280 to 760 s inside `sbt check`.
- The feature-set version stays in `Provenance.modelVersion` for now (interim, carried to Phase 5).
- The carried hadoop-classpath risk (Phase 5 portion) stays open.

MANUAL ACTION REQUIRED:
- Human: decide whether H1 to H5, D1-new, D2 and T1 are routed now or carried, and answer Q1 to Q4.
- Human: run the local pipeline at the gate and save the log (ruling 9).
- Human: review the mode change on scripts/emr-smoke-run.sh in the phase commit.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator to the repair-04 human gate. If the minor findings are routed, the order is hadoop-engineer (H1 to H5), then test-engineer (T1, and H4's test side if needed), then domain-engineer (D2, and D1-new if the human wants a schema change). Each owner reruns `sbt check` and quotes it.
````
