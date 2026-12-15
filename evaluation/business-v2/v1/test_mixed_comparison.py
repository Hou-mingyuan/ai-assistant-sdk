import json
from hashlib import sha256
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import mixed_comparison as mixed
from test_readiness import candidate, encoded, fixture
from test_kb_comparison import completed as kb_answer
from test_db_comparison import answer as db_answer


def execution(row):
    db = db_answer(row)
    run_id = "run-" + row["id"]
    db.update(route="database", parentExecutionId=run_id)
    kb = {**kb_answer(row), "parentExecutionId":run_id}
    return {"id": row["id"], "scope": row["scope"].copy(), "route": "hybrid", "executionId":run_id,
            "status": "completed", "outcome": "answer", "database": db, "knowledge": kb}


def envelope(data, cases):
    return json.dumps({"datasetSha256": sha256(data).hexdigest(), "cases": cases}).encode()


def check(rows, cases):
    data = encoded(fixture() + rows)
    return mixed.compare(data, envelope(data, cases))


class MixedComparisonTest(unittest.TestCase):
    def test_sdk_partial_with_rows_and_skipped_step_keeps_original_state(self):
        row = candidate("mixed")
        wire = {"decision":{"route":"MIXED"}, "state":"PARTIAL", "httpStatus":200,
                "databaseResult":"private display text", "answer":"private narrative"}
        run_id = "run-" + row["id"]
        obs = mixed.sdk_parent(row["id"],row["scope"],wire,execution_id=run_id)
        self.assertNotIn("private",json.dumps(obs))
        self.assertNotIn("outcome",obs)
        obs.update(database=execution(row)["database"],knowledge={"id":row["id"],"status":"skipped","parentExecutionId":run_id})
        report = check([row],[obs])
        self.assertEqual(report["caseCounts"],{"partial":1})
        self.assertEqual(report["componentCounts"],{"database":{"table-matched":1},"knowledge":{"skipped":1}})
        with self.assertRaisesRegex(ValueError,"^sdk-terminal-outcome-unresolved$"):
            mixed.sdk_parent(row["id"],row["scope"],wire,outcome="answer")

    def test_sdk_terminal_interpretation_requires_observed_outcome(self):
        row=candidate("mixed")
        wire={"decision":{"route":"MIXED"}, "state":"COMPLETED"}
        with self.assertRaisesRegex(ValueError,"^sdk-terminal-outcome-unresolved$"):
            mixed.sdk_parent(row["id"],row["scope"],wire)
        wire["state"]="UNAVAILABLE"
        obs=mixed.sdk_parent(row["id"],row["scope"],wire)
        self.assertEqual(check([row],[obs])["caseCounts"],{"unavailable":1})
        wire["state"]="NO_EVIDENCE"
        with self.assertRaisesRegex(ValueError,"^sdk-terminal-outcome-unresolved$"):
            mixed.sdk_parent(row["id"],row["scope"],wire,outcome="answer")
        obs=mixed.sdk_parent(row["id"],row["scope"],wire,outcome="insufficient-evidence")
        report=check([row],[obs])
        self.assertEqual(report["observationStatuses"],{"no-evidence":1})
        self.assertEqual(report["caseCounts"],{"outcome-mismatch":1})
    def test_complete_partial_and_lost_response_retain_independent_counts(self):
        rows = [candidate("mixed", i) for i in range(4)]
        observations = [execution(row) for row in rows[:3]]
        observations[1].update(status="partial")
        del observations[1]["outcome"]
        observations[2].update(status="timeout")
        del observations[2]["outcome"], observations[2]["knowledge"]
        report = check(rows, observations)
        self.assertEqual(report["caseCounts"], {"both-component-checks-agree":1,
                         "partial":1, "timeout":1, "missing-observation":1})
        self.assertEqual(report["componentCounts"]["database"], {"table-matched":3,"missing-observation":1})
        self.assertEqual(report["componentCounts"]["knowledge"], {"reference-coverage-complete":2,"missing-observation":2})
        self.assertEqual(report["observationStatuses"]["partial"],1)
        self.assertEqual(report["combinedConclusionSupport"],"unverified")
        self.assertFalse(report["acceptanceReady"])

    def test_completed_parent_cannot_hide_stale_citations_or_wrong_money(self):
        rows = [candidate("mixed", i) for i in range(2)]
        actual = [execution(row) for row in rows]
        actual[0]["knowledge"]["citations"][0]["version"] = "other-version"
        actual[1]["database"]["table"]["rows"][0][0] = "private-value"
        report = check(rows,actual)
        self.assertEqual(report["caseCounts"], {"component-checks-incomplete":2})
        self.assertEqual(report["componentCounts"]["knowledge"], {"reference-coverage-complete":1,"citation-version-mismatch":1})
        self.assertEqual(report["componentCounts"]["database"], {"table-matched":1,"table-mismatch":1})
        self.assertNotIn("private-value",json.dumps(report))

    def test_parent_and_leaf_bindings_block_cross_scope_or_wrong_case(self):
        row = candidate("mixed")
        for field,value,code in (("scope",{},"scope-mismatch"),("route","database","route-mismatch"),
                                ("outcome",None,"observation-invalid")):
            actual = execution(row)
            actual[field] = value
            report = check([row],[actual])
            self.assertEqual(report["caseCounts"], {code:1})
            self.assertEqual(report["componentCounts"]["database"],{code:1})
        actual=execution(row)
        actual["knowledge"]["id"]="wrong-case"
        actual["database"]["scope"]={}
        report=check([row],[actual])
        self.assertEqual(report["caseCounts"],{"component-checks-incomplete":1})
        self.assertEqual(report["componentCounts"],{"database":{"scope-mismatch":1},
                         "knowledge":{"component-binding-invalid":1}})

    def test_empty_evidence_does_not_erase_database_observation(self):
        row=candidate("mixed")
        obs=execution(row)
        obs["knowledge"].update(outcome="insufficient-evidence", retrieved=[],citations=[])
        report=check([row],[obs])
        self.assertEqual(report["componentCounts"],{"database":{"table-matched":1},
                         "knowledge":{"outcome-mismatch":1}})
        self.assertEqual(report["caseCounts"],{"component-checks-incomplete":1})

    def test_two_executions_of_same_case_cannot_be_joined_into_one_pass(self):
        row=candidate("mixed")
        obs=execution(row)
        obs["knowledge"]["parentExecutionId"]="different-run"
        report=check([row],[obs])
        self.assertEqual(report["caseCounts"],{"component-checks-incomplete":1})
        self.assertEqual(report["componentCounts"],{"database":{"table-matched":1},"knowledge":{"component-binding-invalid":1}})
        del obs["executionId"]
        self.assertEqual(check([row],[obs])["caseCounts"],{"execution-binding-invalid":1})
        self.assertNotIn("different-run", json.dumps(report))

    def test_one_execution_cannot_supply_two_cases_in_either_input_order(self):
        rows = [candidate("mixed", i) for i in range(2)]
        observations = [execution(row) for row in rows]
        for obs in observations:
            obs["executionId"] = "duplicate-private-run"
            for name in ("knowledge", "database"):
                obs[name]["parentExecutionId"] = obs["executionId"]
        for ordered in (observations, observations[::-1]):
            report = check(rows, ordered)
            self.assertEqual(report["gap"], "observation-execution-conflict")
            self.assertIsNone(report["caseCounts"])
            self.assertIsNone(report["componentCounts"])
            self.assertNotIn("duplicate-private-run", json.dumps(report))

    def test_terminal_clarification_requires_no_invented_results(self):
        row = candidate("mixed",outcome="clarification")
        row["labels"].update(expectedRoute="clarify")
        del row["labels"]["expectedDatabase"],row["labels"]["expectedKnowledge"]
        obs=dict(id=row["id"],scope=row["scope"],route="clarify",status="completed",outcome="clarification")
        report=check([row],[obs])
        self.assertEqual(report["caseCounts"],{"negative-outcome-only":1})
        for side in report["componentCounts"].values():
            self.assertEqual(side,{"not-required":1})

    def test_alignment_and_full_input_validation_suppress_partial_counts(self):
        row=candidate("mixed")
        for observations in ([execution(row),execution(row)], [execution(candidate("mixed",2))]):
            report=check([row],observations)
            self.assertIsNone(report["componentCounts"])
        excluded=candidate("mixed",1)
        excluded.update(split="train",turns=row["turns"])
        self.assertEqual(check([row,excluded],[])["gap"],"dataset-invalid")
        report=check([row,candidate("db"),candidate("kb")],[])
        self.assertEqual(report["eligibleCases"],1)

    def test_reference_gap_keeps_other_valid_branch_and_negative_status(self):
        row=candidate("mixed")
        obs=execution(row)
        del row["labels"]["expectedDatabase"]["businessDefinitionVersion"]
        report=check([row],[obs])
        self.assertEqual(report["caseCounts"],{"reference-incomplete":1})
        self.assertEqual(report["componentCounts"]["knowledge"],{"reference-coverage-complete":1})
        self.assertEqual(report["componentCounts"]["database"],{"reference-incomplete":1})

    def test_mixed_decimal_check_uses_original_lexemes(self):
        row=candidate("mixed")
        row["labels"]["expectedDatabase"].update(rows=[[91.125]], decimalComparison="explicit-tolerance",absoluteTolerance=0.125)
        data=encoded(fixture()+[row]).replace(b"91.125",b"91.125000000000000000000000001")
        obs=execution(row)
        obs["database"]["table"]["rows"]=[[91]]
        report=mixed.compare(data,envelope(data,[obs]))
        self.assertEqual(report["componentCounts"]["database"],{"table-mismatch":1})

    def test_exclusive_cli_report_contains_only_aggregates(self):
        row=candidate("mixed")
        data=encoded(fixture()+[row])
        with tempfile.TemporaryDirectory(prefix="b69-mixed-") as d:
            src,out=Path(d)/"fixture.jsonl",Path(d)/"report.json"
            src.write_bytes(data)
            args=[sys.executable,"-B",mixed.__file__,str(src),"--report",str(out)]
            wire=envelope(data,[execution(row)])
            first=subprocess.run(args,input=wire,capture_output=True,check=True)
            original=out.read_bytes()
            self.assertEqual(json.loads(first.stdout),json.loads(original))
            self.assertNotIn(row["id"].encode(),original)
            self.assertNotEqual(subprocess.run(args,input=wire,capture_output=True).returncode,0)
            self.assertEqual(out.read_bytes(),original)
