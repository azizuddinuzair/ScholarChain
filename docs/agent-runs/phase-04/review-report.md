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
