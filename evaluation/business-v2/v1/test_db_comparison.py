import copy
from hashlib import sha256
from itertools import permutations
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import db_comparison as db
from test_readiness import candidate, encoded, fixture


def answer(row):
    gold = row["labels"]["expectedDatabase"]
    return dict(id=row["id"], status="completed", route="database", outcome="answer",
                scope=row["scope"].copy(), table={k: copy.deepcopy(gold[k])
                for k in ("columns", "rows", "businessDefinitionVersion")})


def envelope(dataset, observations):
    return json.dumps(dict(datasetSha256=sha256(dataset).hexdigest(), cases=observations)).encode()


def run(rows, observations):
    dataset = encoded(fixture() + rows)
    return db.compare(dataset, envelope(dataset, observations))


class DbComparisonTest(unittest.TestCase):
    def test_original_question_scope_and_business_version_must_match(self):
        row = candidate()
        for change, code in (
            (lambda o: None, "table-matched"),
            (lambda o: o["scope"].update(authorizationVersion="old"), "scope-mismatch"),
            (lambda o: o.update(route="knowledge"), "route-mismatch"),
            (lambda o: o.update(outcome="refusal"), "outcome-mismatch"),
            (lambda o: o["table"].update(businessDefinitionVersion="old"), "business-version-mismatch"),
            (lambda o: o["table"].update(columns=["税前金额"]), "table-mismatch"),
            (lambda o: o["table"].update(rows=[["100.0"]]), "table-mismatch"),
        ):
            actual = answer(row)
            change(actual)
            self.assertEqual(run([row], [actual])["caseCounts"], {code: 1})

    def test_quota_and_results_keep_distinct_denominators(self):
        rows = [candidate(index=i) for i in range(6)] + [candidate("mixed"), candidate("kb")]
        actual = [answer(rows[0])] + [
            dict(id=r["id"], status=status) for r, status in zip(rows[1:], db.TERMINAL_FAILURES)]
        report = run(rows, actual)
        self.assertEqual(report["eligibleCases"], 6)
        self.assertEqual(report["caseCounts"], dict.fromkeys(
            ["table-matched", "missing-observation", *db.TERMINAL_FAILURES], 1))
        self.assertEqual(sum(report["observationStatuses"].values()), 6)
        self.assertEqual(report["expectedOutcomes"], {"answer": 6})
        self.assertEqual(report["qualityClaim"], "none")
        self.assertFalse(report["acceptanceReady"])

    def test_negative_results_track_only_declared_outcome(self):
        for outcome in ("no-results", "refusal", "clarification", "insufficient-evidence"):
            row = candidate(outcome=outcome)
            actual = answer(row)
            del row["labels"]["expectedDatabase"], actual["table"]
            actual.update(outcome=outcome)
            self.assertEqual(run([row], [actual])["caseCounts"], {"negative-outcome-agrees": 1})
            actual["table"] = {"rows": [["unexpected"]]}
            self.assertEqual(run([row], [actual])["caseCounts"], {"unexpected-result": 1})

    def test_unordered_duplicates_and_ordering(self):
        row = candidate()
        gold = row["labels"]["expectedDatabase"]
        gold.update(rows=[["A"], ["B"], ["B"]])
        actual = answer(row)
        actual["table"]["rows"].reverse()
        self.assertEqual(run([row], [actual])["caseCounts"], {"table-mismatch": 1})
        gold["rowOrderMatters"] = False
        self.assertEqual(run([row], [actual])["caseCounts"], {"table-matched": 1})
        actual["table"]["rows"] = [["A"], ["A"], ["B"]]
        self.assertEqual(run([row], [actual])["caseCounts"], {"table-mismatch": 1})

    def test_unordered_tolerance_needs_one_to_one_assignment(self):
        row = candidate()
        row["labels"]["expectedDatabase"].update(rows=[[1],[0]], rowOrderMatters=False,
                                                decimalComparison="explicit-tolerance", absoluteTolerance=1)
        actual = answer(row)
        for values, expected in (([0,2], "table-matched"), ([2,2], "table-mismatch"),
                                 ([False,2], "table-mismatch"), (["0",2], "table-mismatch")):
            actual["table"]["rows"] = [[v] for v in values]
            self.assertEqual(run([row], [actual])["caseCounts"], {expected: 1})

    def test_assignment_against_exhaustive_permutation_oracle(self):
        for mask in range(512):
            graph = [[r for r in range(3) if mask & (1 << (3*l+r))] for l in range(3)]
            expected = any(all(r in graph[l] for l, r in enumerate(p)) for p in permutations(range(3)))
            self.assertEqual(db._perfect_match(graph), expected, graph)

    def test_comparison_preserves_source_decimal_precision(self):
        row = candidate()
        row["labels"]["expectedDatabase"].update(rows=[[91.125]], absoluteTolerance=0.125,
                                                decimalComparison="explicit-tolerance")
        dataset = encoded(fixture() + [row]).replace(b"91.125", b"91.125000000000000000000000001")
        actual = answer(row)
        actual["table"]["rows"] = [[91]]
        obs = envelope(dataset, [actual])
        self.assertEqual(db.compare(dataset, obs)["caseCounts"], {"table-mismatch": 1})
        actual["table"]["rows"] = [[91.125]]
        self.assertEqual(db.compare(dataset, envelope(dataset,[actual]))["caseCounts"], {"table-matched": 1})

    def test_full_input_leaks_ineligible_observations_and_duplicate_ids_fail_closed(self):
        row = candidate()
        excluded = candidate(index=7)
        excluded.update(split="dev", turns=row["turns"])
        self.assertEqual(run([row, excluded], [])["gap"], "dataset-invalid")
        actual = answer(row)
        for obs in ([actual, actual], [dict(id="EX-DB-001", status="failed")]):
            result = run([row], obs)
            self.assertFalse(result["inputValid"])
            self.assertIsNone(result["caseCounts"])
        ds = encoded(fixture()+[row])
        self.assertEqual(db.compare(ds+b"\n", envelope(ds,[actual]))["gap"], "dataset-binding-mismatch")

    def test_invalid_observation_is_counted_and_reports_omit_input(self):
        row = candidate()
        actual = answer(row)
        actual["table"]["rows"] = [[{"private-field": "private-value"}]]
        report = run([row], [actual])
        self.assertEqual(report["caseCounts"], {"observation-invalid": 1})
        for token in ("private", row["id"], row["scope"]["fixturePrincipal"]):
            self.assertNotIn(token, json.dumps(report))

    def test_empty_cohort_and_invalid_reference_never_produce_table_credit(self):
        empty = run([], [])
        self.assertEqual((empty["eligibleCases"], empty["caseCounts"]), (0, {}))
        self.assertFalse(empty["acceptanceReady"])
        contradictory = candidate(outcome="no-results")
        self.assertEqual(run([contradictory], [])["caseCounts"], {"reference-inconsistent": 1})
        unspecific = candidate()
        del unspecific["scope"]
        report = run([unspecific], [dict(id=unspecific["id"], status="timeout")])
        self.assertEqual(report["caseCounts"], {"reference-incomplete": 1})
        self.assertEqual(report["observationStatuses"], {"timeout": 1})

    def test_resources_or_malformed_observations_never_silently_pass(self):
        row = candidate()
        gold = row["labels"]["expectedDatabase"]
        gold.update(rows=[[0]]*101, decimalComparison="explicit-tolerance", absoluteTolerance=1,
                    rowOrderMatters=False)
        report = run([row], [answer(row)])
        self.assertEqual(report["caseCounts"], {"comparison-limit": 1})
        ds = encoded(fixture()+[candidate()])
        for obs in (b'{"cases":[],"cases":[]}', b'{"x":NaN}', b'\xff', b'[]'):
            self.assertFalse(db.compare(ds, obs)["inputValid"])

    def test_command_reads_stdin_and_preserves_existing_report(self):
        with tempfile.TemporaryDirectory(prefix="db-compare-test-") as d:
            ds = encoded(fixture()+[candidate()])
            source, output = Path(d)/"synthetic.jsonl", Path(d)/"report.json"
            source.write_bytes(ds)
            args = [sys.executable,"-B",str(Path(db.__file__)),str(source),"--report",str(output)]
            obs = envelope(ds,[answer(candidate())])
            first = subprocess.run(args,input=obs,capture_output=True,check=True)
            stored = output.read_bytes()
            self.assertEqual(json.loads(first.stdout),json.loads(stored))
            self.assertEqual(json.loads(stored)["observationsSha256"],sha256(obs).hexdigest())
            second = subprocess.run(args,input=obs,capture_output=True)
            self.assertEqual(second.returncode,1)
            self.assertEqual(output.read_bytes(),stored)
            self.assertNotIn(d.encode(),second.stdout+second.stderr)
