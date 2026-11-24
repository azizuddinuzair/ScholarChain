"""Static checks of the experiment manifests against the experiment-manifest-v1 contract that
scripts/run-experiment.sh enforces, and of the load generator's source (read as text; no script is
executed)."""

import json
import os
import re
import unittest

EXP = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO = os.path.dirname(EXP)
MANIFESTS = ["elasticity-v1.json", "failure-recovery-v1.json", "performance-v1.json"]
LOAD = os.path.join(REPO, "load-tests", "graph-read-load.sh")


def load(name):
    with open(os.path.join(EXP, name), encoding="utf-8") as fh:
        return json.load(fh)


def arg(cmd, flag):
    return cmd[cmd.index(flag) + 1]


class ManifestContractTest(unittest.TestCase):
    def test_contract_fields(self):
        for name in MANIFESTS:
            with self.subTest(name=name):
                m = load(name)
                self.assertEqual(m["schemaVersion"], "experiment-manifest-v1")
                self.assertRegex(m["id"], r"^[a-z0-9][a-z0-9-]{0,63}$")
                self.assertEqual(m["id"] + ".json", name)
                self.assertIsInstance(m["description"], str)
                cmd = m["command"]
                self.assertTrue(cmd and all(isinstance(c, str) for c in cmd))
                prog = os.path.realpath(os.path.join(REPO, cmd[0]))
                self.assertTrue(prog.startswith(EXP + os.sep) or prog.startswith(os.path.join(REPO, "load-tests") + os.sep))
                self.assertTrue(os.path.isfile(prog), cmd[0])
                mm = m["limits"]["maxMinutes"]
                self.assertIsInstance(mm, int)
                self.assertTrue(1 <= mm <= 240)
                self.assertTrue(m["metrics"] and all(isinstance(x, str) for x in m["metrics"]))
                for key in ("region", "commitSha", "datasetSnapshot", "configuration", "startEndTimes", "runIds"):
                    self.assertIn(key, m)
                self.assertEqual(m["region"], "us-east-2")
                self.assertNotRegex(json.dumps(m), r"(?<!\d)\d{12}(?!\d)")  # no account IDs

    def test_load_parameters_within_caps_and_time_limit(self):
        for name in ("elasticity-v1.json", "failure-recovery-v1.json"):
            with self.subTest(name=name):
                m = load(name)
                cmd = m["command"]
                steps = [int(x) for x in arg(cmd, "--steps").split(",")]
                secs = int(arg(cmd, "--step-seconds"))
                self.assertTrue(all(1 <= c <= 64 for c in steps))
                self.assertLessEqual(len(steps) * secs, 1200)
                self.assertEqual(len(steps) * secs, m["limits"]["loadSeconds"])
                self.assertEqual(max(steps), m["limits"]["maxConcurrency"])
                observe = int(arg(cmd, "--observe-minutes")) if "--observe-minutes" in cmd else 0
                clock = 2 * m["limits"]["clockSampleMaxSecondsEach"]  # start and end clock samples
                self.assertGreaterEqual(m["limits"]["maxMinutes"] * 60, len(steps) * secs + observe * 60 + clock + 30)
                self.assertNotIn("--output-dir", cmd)
                self.assertNotIn("--dry-run", cmd)
                self.assertEqual(m["limits"]["llmCalls"], 0)

    def test_elasticity_scaling_target(self):
        m = load("elasticity-v1.json")
        self.assertEqual(m["limits"]["evidenceGraphApiTasks"], {"min": 1, "max": 4, "cpuUnits": 256, "memoryMiB": 2048})
        self.assertEqual(int(arg(m["command"], "--observe-minutes")), 30)
        text = " ".join(m["metrics"])
        for metric in ("RunningTaskCount", "DesiredTaskCount", "CPUUtilization", "RequestCountPerTarget",
                       "TargetResponseTime", "HTTPCode_Target_5XX"):
            self.assertIn(metric, text)

    def test_live_experiments_sample_the_clock(self):
        # Review M1 / ruling R5: both live experiments run inside clocked-run.sh, which samples the
        # workstation-to-AWS offset before and after; every mixed-clock summary reads --clock.
        for name, wrapped in (("elasticity-v1.json", "experiments/bin/elasticity-run.sh"),
                              ("failure-recovery-v1.json", "load-tests/graph-read-load.sh")):
            with self.subTest(name=name):
                m = load(name)
                self.assertEqual(m["command"][:3], ["experiments/bin/clocked-run.sh", "--", wrapped])
                self.assertTrue(os.path.isfile(os.path.join(REPO, wrapped)))
                self.assertLessEqual(m["limits"]["clockSampleMaxSecondsEach"], 60)
                self.assertIn("clockSynchronization", m)
                for s in m["summarize"]:
                    if " scaling " in s or " recovery " in s:
                        self.assertIn("--clock <run dir>/clock", s)
                self.assertTrue(any("clock/clock-start.csv" in x for x in m["metrics"]))
        perf = load("performance-v1.json")
        self.assertEqual(arg(perf["command"], "--clock-root"), "target/experiments/performance-v1-clock")
        self.assertIn("clock --phase start", perf["runs"]["emr"][0])
        self.assertIn("clock --phase end", perf["runs"]["emr"][0])

    def test_clocked_run_source(self):
        with open(os.path.join(EXP, "bin", "clocked-run.sh"), encoding="utf-8") as fh:
            code = [ln for ln in fh.read().splitlines() if not ln.lstrip().startswith("#")]
        text = "\n".join(code)
        self.assertIn('clock --phase "$1"', text)
        self.assertIn("clock_sample start", text)
        self.assertIn("clock_sample end", text)
        self.assertNotRegex(text, r"(^|\s)aws\s")  # no AWS CLI call
        self.assertNotRegex(text, r"set -x|xtrace")

    def test_poll_directory_and_duration_match_readme(self):
        # Review m1: the poll starts before run-experiment.sh creates <run dir>, so the manifests and
        # the README both use <poll dir> = target/experiments/<id>-poll-<UTC stamp>, with one duration.
        with open(os.path.join(EXP, "README.md"), encoding="utf-8") as fh:
            readme = fh.read()
        for exp_id in ("elasticity-v1", "failure-recovery-v1"):
            with self.subTest(exp_id=exp_id):
                m = load(exp_id + ".json")
                text = json.dumps(m)
                self.assertNotIn("<run dir>/poll", text)
                pat = r"--duration-minutes (\d+) --out-dir target/experiments/" + re.escape(exp_id) + r"-poll-<UTC stamp>"
                in_manifest = re.findall(pat, " ".join(m["collect"]))
                in_readme = re.findall(pat, readme)
                self.assertEqual(len(in_manifest), 1)
                self.assertTrue(in_readme)
                self.assertEqual(set(in_readme), set(in_manifest))
                for s in m["summarize"]:
                    if "--poll " in s or "--tasks " in s:
                        self.assertIn("<poll dir>/", s)
        self.assertNotIn("<run dir>/poll", readme)

    def test_stop_task_only_in_human_step(self):
        for name in MANIFESTS:
            m = load(name)
            self.assertNotIn("stop-task", " ".join(m["command"]))
        fr = load("failure-recovery-v1.json")
        self.assertIn("stop-task", " ".join(fr["humanRunStep"]["commands"]))
        self.assertIn("human", fr["humanRunStep"]["who"])


class LoadScriptSourceTest(unittest.TestCase):
    def setUp(self):
        with open(LOAD, encoding="utf-8") as fh:
            self.code = [ln for ln in fh.read().splitlines() if not ln.lstrip().startswith("#")]

    def test_only_graph_routes(self):
        v1 = [ln.strip() for ln in self.code if "/v1/" in ln]
        allowed = {
            "readonly ROUTE_NEIGHBORS='GET /v1/graph/nodes/{id}/neighbors'",
            "readonly ROUTE_NODE='GET /v1/graph/nodes/{id}'",
            "readonly GRAPH_PREFIX='/v1/graph/nodes/'",
            '[[ $url == "${BASE_URL}${GRAPH_PREFIX}"* && $url != *"/v1/query"* && $url != *..* ]] || return 3',
        }
        self.assertEqual(set(v1), allowed)

    def test_caps_are_constants(self):
        text = "\n".join(self.code)
        self.assertIn("readonly MAX_CONCURRENCY=64", text)
        self.assertIn("readonly MAX_TOTAL_SECONDS=1200", text)
        self.assertRegex(text, r"in_range \"\$c\" 1 \"\$MAX_CONCURRENCY\" \|\| die 3")
        self.assertRegex(text, r"\(\(TOTAL_SECONDS <= MAX_TOTAL_SECONDS\)\) \|\| die 3")

    def test_token_never_on_command_line_or_echoed(self):
        uses = [ln.strip() for ln in self.code if re.search(r"\$\{?TOKEN\b|^\s*TOKEN=", ln)]
        self.assertEqual(uses, [
            "TOKEN=${!TOKEN_ENV}",
            '[[ $TOKEN != *[\\"\\\\$\'\\n\'$\'\\r\']* ]] || die 4 "the token in ${TOKEN_ENV} contains a quote, backslash or line break (unsupported; value not shown)"',
            'res="$(printf \'header = "Authorization: Bearer %s"\\n\' "$TOKEN" |',
        ])
        self.assertNotRegex("\n".join(self.code), r"set -x|xtrace")


if __name__ == "__main__":
    unittest.main()
