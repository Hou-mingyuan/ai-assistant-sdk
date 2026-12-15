from hashlib import sha256
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import intent_comparison as intent
from test_readiness import candidate, encoded, fixture


def scenario(route, i):
    row = candidate("intent", i)
    labels = row["labels"]
    labels.update(expectedRoute=route, expectedOutcome="clarification" if route == "clarify" else "answer")
    if route in ("knowledge", "hybrid"):
        labels["expectedKnowledge"] = candidate("kb")["labels"]["expectedKnowledge"]
    if route in ("database", "hybrid"):
        labels["expectedDatabase"] = candidate("db")["labels"]["expectedDatabase"]
    return row


def observation(row):
    return dict(id=row["id"], scope=row["scope"].copy(), status="completed",
                route=row["labels"]["expectedRoute"], outcome=row["labels"]["expectedOutcome"])


def envelope(data, obs):
    return json.dumps(dict(datasetSha256=sha256(data).hexdigest(), cases=obs)).encode()


def run(rows, obs):
    data = encoded(fixture() + rows)
    return intent.compare(data, envelope(data, obs))


class IntentComparisonTest(unittest.TestCase):
    def test_sdk_mixed_decision_is_hybrid_without_inventing_execution(self):
        row = scenario("hybrid", 0)
        actual = intent.sdk_decision(row["id"], row["scope"],
                                     {"route": "MIXED", "httpStatus": 503, "message": "private"})
        report = run([row], [actual])
        self.assertEqual(report["caseCounts"], {"route-only-agrees": 1})
        self.assertEqual(report["observationStatuses"], {"routed": 1})
        self.assertEqual(report["perRoute"]["hybrid"]["truePositive"], 1)
        self.assertNotIn("outcome", actual)
        self.assertNotIn("private", json.dumps(actual))
        with self.assertRaisesRegex(ValueError, "^sdk-route-unrecognized$"):
            intent.sdk_decision(row["id"], row["scope"], {"route": "private"})

    def test_confusion_counts_and_macro_have_the_predeclared_seven_routes(self):
        rows = [scenario(route, i) for i, route in enumerate(intent.ROUTES)]
        actual = [observation(r) for r in rows]
        actual[0]["route"] = "database"  # chat -> database
        report = run(rows, actual)
        self.assertEqual(report["routeMatrix"]["chat"]["database"], 1)
        self.assertEqual(report["perRoute"]["chat"]["falseNegative"], 1)
        self.assertIsNone(report["perRoute"]["chat"]["precision"])
        self.assertEqual(report["perRoute"]["database"]["precision"], 0.5)
        self.assertAlmostEqual(report["macroF1"], (5 + 2/3) / 7)
        self.assertEqual(report["caseCounts"], {"route-and-outcome-agree": 6, "route-mismatch": 1})
        self.assertFalse(report["acceptanceReady"])
        self.assertEqual(report["qualityClaim"], "none")

    def test_failures_before_and_after_decision_and_missing_case(self):
        rows = [scenario("chat", i) for i in range(4)]
        timeout = observation(rows[0])
        timeout.update(status="timeout")
        del timeout["outcome"]
        wrong = observation(rows[1])
        wrong.update(status="failed", route="form")
        del wrong["outcome"]
        report = run(rows, [timeout, wrong, {"id": rows[2]["id"], "status": "cancelled"}])
        self.assertEqual(report["eligibleCases"], 4)
        self.assertEqual(report["routeMatrix"]["chat"][intent.NO_PREDICTION], 2)
        self.assertEqual(report["routeMatrix"]["chat"]["form"], 1)
        self.assertEqual(report["perRoute"]["chat"]["recall"], 0.25)
        self.assertEqual(report["caseCounts"], {"cancelled":1,"failed":1,"timeout":1,"missing-observation":1})
        self.assertIsNone(report["macroF1"])

    def test_invalid_scope_or_inapplicable_labels_never_award_prediction_credit(self):
        rows = [scenario("database", i) for i in range(3)]
        obs = [observation(row) for row in rows]
        del rows[0]["labels"]["expectedDatabase"]
        obs[1]["scope"]["fixturePrincipal"] = "private-principal"
        obs[2]["route"] = {"private-route": "confidential"}
        report = run(rows, obs)
        self.assertEqual(report["routeMatrix"]["database"][intent.NO_PREDICTION], 3)
        self.assertEqual(report["caseCounts"], {"reference-incomplete":1,"scope-mismatch":1,"observation-invalid":1})
        for value in ("private-principal","private-route","confidential",rows[0]["id"]):
            self.assertNotIn(value,json.dumps(report))

    def test_agreed_route_with_wrong_outcome_does_not_become_a_correct_task(self):
        row = scenario("knowledge", 0)
        actual = observation(row)
        actual["outcome"] = "refusal"
        report = run([row], [actual])
        self.assertEqual(report["perRoute"]["knowledge"]["recall"], 1)
        self.assertEqual(report["caseCounts"], {"outcome-mismatch":1})

    def test_population_binding_and_empty_cases(self):
        rows = [scenario("chat",0), candidate("mixed"), candidate("db")]
        actual = observation(rows[0])
        self.assertEqual(run(rows,[actual])["eligibleCases"], 1)
        for invalid in ([actual,actual],[dict(id=rows[1]["id"],status="failed")]):
            report=run(rows,invalid)
            self.assertFalse(report["inputValid"])
            self.assertIsNone(report["routeMatrix"])
        data=encoded(fixture())
        self.assertEqual(intent.compare(data+b"\n",envelope(data,[]))["gap"],"dataset-binding-mismatch")
        empty=intent.compare(data,envelope(data,[]))
        self.assertEqual(empty["eligibleCases"],0)
        self.assertIsNone(empty["macroF1"])

    def test_cli_exclusive_output_and_no_plaintext(self):
        row = scenario("page",0)
        data = encoded(fixture()+[row])
        with tempfile.TemporaryDirectory(prefix="b65-intent-") as directory:
            src, out = Path(directory)/"fixture.jsonl", Path(directory)/"aggregate.json"
            src.write_bytes(data)
            cmd=[sys.executable,"-B",intent.__file__,str(src),"--report",str(out)]
            payload=envelope(data,[observation(row)])
            first=subprocess.run(cmd,input=payload,capture_output=True,check=True)
            stored=out.read_bytes()
            self.assertEqual(json.loads(first.stdout),json.loads(stored))
            self.assertNotIn(row["id"].encode(),stored)
            self.assertNotEqual(subprocess.run(cmd,input=payload,capture_output=True).returncode,0)
            self.assertEqual(out.read_bytes(),stored)
