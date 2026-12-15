from contextlib import redirect_stdout
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import readiness
import validator


ROOT = Path(__file__).parent


def encoded(rows):
    return ("\n".join(json.dumps(row, ensure_ascii=False) for row in rows) + "\n").encode("utf-8")


def fixture():
    # Test-only declarations are generated in memory; they are never evidence
    # of approved real business questions or independent human reviewers.
    rows = [json.loads(line) for line in (ROOT / "examples.jsonl").read_text(encoding="utf-8").splitlines()]
    for row in rows:
        row["scope"]["businessTimezone"] = "UTC"
    return rows


def candidate(task="db", index=0, outcome="answer"):
    source = {row["taskType"]: row for row in fixture()}[task]
    source["id"] = f"TEST-{task.upper()}-{index}"
    source["scenarioGroup"] = f"test-{task}-{index}"
    source["documentGroup"] = f"test-doc-{task}-{index}"
    source["split"] = "holdout"
    source["turns"] = [{"role": "user", "text": f"test only {task} scenario {index}"}]
    if task == "multi-turn":
        source["turns"].append({"role": "user", "text": f"test only followup {task} {index}"})
    source["provenance"].update(source="approved-business-question", consentOrApprovalRef="approval:test-only")
    labels = source["labels"]
    labels["expectedOutcome"] = outcome
    if "expectedKnowledge" in labels:
        knowledge = labels["expectedKnowledge"]
        knowledge["requiredDocumentVersions"] = {doc: "test-version" for doc in knowledge["relevantDocumentIds"]}
    return source


def ready_rows(db=300, kb=300, mixed=100, intent=200, multi=100):
    rows = fixture()
    for task, count in (("db", db), ("kb", kb), ("mixed", mixed), ("intent", intent), ("multi-turn", multi)):
        rows.extend(candidate(task, index) for index in range(count))
    return rows


def gaps(report):
    return {item["code"]: item["count"] for item in report["gaps"]}


class BusinessReadinessTest(unittest.TestCase):
    def check(self, rows):
        return readiness.check_bytes(encoded(rows))

    def test_exact_thresholds_pass_only_local_declarations(self):
        report = self.check(ready_rows())
        self.assertTrue(report["inputValid"])
        self.assertTrue(report["localReady"])
        self.assertEqual(report["counts"]["approvedSourceHoldout"], 1000)
        self.assertEqual(report["counts"]["approvedHoldoutByTask"],
                         {"db": 300, "kb": 300, "mixed": 100, "intent": 200, "multi-turn": 100})
        self.assertEqual(gaps(report), {})
        self.assertFalse(report["acceptanceReady"])
        self.assertEqual(report["qualityClaim"], "none")
        self.assertTrue(all(item["status"] == "unverified" for item in report["externalRequirements"]))
        self.assertEqual(len(report["externalRequirements"]), 9)

    def test_each_threshold_shortfall_and_mixed_never_fills_pure_quota(self):
        for values, expected in [({"db": 299, "mixed": 101}, {"holdout-db-shortfall": 1}),
                                 ({"kb": 299, "mixed": 101}, {"holdout-kb-shortfall": 1}),
                                 ({"intent": 199}, {"holdout-total-shortfall": 1})]:
            with self.subTest(values=values):
                report = self.check(ready_rows(**values))
                self.assertFalse(report["localReady"])
                self.assertEqual(gaps(report), expected)

    def test_synthetic_holdout_and_approved_train_dev_never_count(self):
        rows = ready_rows()
        db = next(row for row in rows if row["id"] == "TEST-DB-0")
        db["provenance"].update(source="synthetic-authored", consentOrApprovalRef="synthetic:test-only")
        for split, index in [("train", 400), ("dev", 401)]:
            extra = candidate("db", index)
            extra["split"] = split
            rows.append(extra)
        report = self.check(rows)
        self.assertEqual(report["counts"]["approvedSourceHoldout"], 999)
        self.assertEqual(report["counts"]["excludedSyntheticHoldout"], 2)
        self.assertEqual(gaps(report), {"holdout-total-shortfall": 1, "holdout-db-shortfall": 1})

    def test_approved_production_failure_and_consent_are_candidates(self):
        row = candidate()
        row["provenance"].update(source="approved-production-failure", consentOrApprovalRef="consent:test-only")
        report = self.check(fixture() + [row])
        self.assertTrue(report["inputValid"])
        self.assertEqual(report["counts"]["approvedSourceHoldout"], 1)

    def test_thousand_synthetic_holdout_records_cannot_satisfy_any_quota(self):
        rows = ready_rows()
        for row in rows:
            row["provenance"].update(source="synthetic-authored", consentOrApprovalRef="synthetic:test-only")
        report = self.check(rows)
        self.assertTrue(report["inputValid"])
        self.assertEqual(report["counts"]["approvedSourceHoldout"], 0)
        self.assertEqual(gaps(report), {"holdout-total-shortfall": 1000,
                                       "holdout-db-shortfall": 300, "holdout-kb-shortfall": 300})

    def test_multiturn_database_answers_do_not_replace_pure_database_cases(self):
        report = self.check(ready_rows(db=0, multi=400))
        self.assertEqual(report["counts"]["approvedSourceHoldout"], 1000)
        self.assertEqual(gaps(report), {"holdout-db-shortfall": 300})

    def test_full_validation_catches_train_and_synthetic_leak_before_counting(self):
        rows = ready_rows()
        rows[0]["turns"][0]["text"] = rows[5]["turns"][0]["text"]
        report = self.check(rows)
        self.assertFalse(report["inputValid"])
        self.assertIsNone(report["counts"])
        self.assertEqual(gaps(report), {"input-invalid": 1})
        self.assertIn("question-split-leak", report["validation"]["failureCodeCounts"])

    def test_document_leak_in_excluded_split_is_not_hidden(self):
        rows = fixture() + [candidate("kb")]
        rows[-1]["documentGroup"] = rows[1]["documentGroup"]
        report = self.check(rows)
        self.assertIn("document-split-leak", report["validation"]["failureCodeCounts"])
        self.assertIsNone(report["counts"])

    def test_every_candidate_including_intent_requires_full_scope(self):
        for task in sorted(validator.TASK_TYPES):
            rows = fixture() + [candidate(task)]
            del rows[-1]["scope"]
            report = self.check(rows)
            self.assertTrue(report["inputValid"])
            self.assertEqual(gaps(report)["scope-missing"], 1)
            rows[-1]["scope"] = {"businessTimezone": "UTC"}
            report = self.check(rows)
            self.assertFalse(report["inputValid"])
            self.assertIn("schema-required", report["validation"]["failureCodeCounts"])

    def test_non_candidates_keep_b42_optional_scope_semantics(self):
        rows = fixture()
        for row in rows:
            del row["scope"]
        report = self.check(rows)
        self.assertTrue(report["inputValid"])
        self.assertNotIn("scope-missing", gaps(report))

    def test_database_business_version_must_be_nonblank(self):
        for value in [None, "", " \t"]:
            row = candidate()
            if value is None or value == "":
                row["labels"]["expectedDatabase"].pop("businessDefinitionVersion")
            else:
                row["labels"]["expectedDatabase"]["businessDefinitionVersion"] = value
            report = self.check(fixture() + [row])
            self.assertTrue(report["inputValid"])
            self.assertIn("database-business-version-missing", gaps(report))

    def test_every_referenced_document_needs_its_own_nonblank_version(self):
        for versions in [{}, {"unrelated-document": "v1"}, {"doc-travel-v1": " "},
                         {"doc-travel-v1": "v1"}]:
            row = candidate("kb")
            knowledge = row["labels"]["expectedKnowledge"]
            knowledge["relevantDocumentIds"].append("second-document")
            knowledge["requiredDocumentVersions"] = versions
            report = self.check(fixture() + [row])
            self.assertEqual(gaps(report)["knowledge-document-version-missing"], 1)
        knowledge["requiredDocumentVersions"] = {"doc-travel-v1": "v1", "second-document": "v2"}
        self.assertNotIn("knowledge-document-version-missing", gaps(self.check(fixture() + [row])))

    def test_knowledge_answer_cannot_claim_no_evidence_or_empty_gold_labels(self):
        cases = [("evidenceInsufficient", True, "knowledge-answer-evidence-insufficient"),
                 ("relevantDocumentIds", [], "knowledge-answer-documents-missing"),
                 ("relevantChunkIds", [], "knowledge-answer-chunks-missing"),
                 ("requiredClaims", [], "knowledge-answer-claims-missing")]
        for key, value, code in cases:
            row = candidate("kb")
            row["labels"]["expectedKnowledge"][key] = value
            report = self.check(fixture() + [row])
            self.assertTrue(report["inputValid"])
            self.assertIn(code, gaps(report))

    def test_existing_validator_rejects_whitespace_knowledge_labels_before_readiness(self):
        row = candidate("kb")
        row["labels"]["expectedKnowledge"]["requiredClaims"] = [" "]
        report = self.check(fixture() + [row])
        self.assertFalse(report["inputValid"])
        self.assertIn("knowledge-list", report["validation"]["failureCodeCounts"])
        self.assertIsNone(report["counts"])

    def test_knowledge_reference_needs_document_group_for_leakage_checks(self):
        row = candidate("kb")
        del row["documentGroup"]
        self.assertIn("knowledge-document-group-missing", gaps(self.check(fixture() + [row])))

    def test_intent_and_multiturn_routes_cannot_bypass_result_requirements(self):
        for task in ["intent", "multi-turn"]:
            for route in ["database", "knowledge", "hybrid"]:
                row = candidate(task)
                labels = row["labels"]
                labels["expectedRoute"] = route
                labels.pop("expectedDatabase", None)
                report = self.check(fixture() + [row])
                self.assertTrue(report["inputValid"])
                if route in {"database", "hybrid"}:
                    self.assertIn("database-expectation-missing", gaps(report))
                if route in {"knowledge", "hybrid"}:
                    self.assertIn("knowledge-expectation-missing", gaps(report))

    def test_routed_database_expectations_reuse_existing_row_and_decimal_checks(self):
        for task in ["intent", "multi-turn"]:
            for field, value in [("columns", []), ("rows", [["1", "2"]]), ("rows", [[1]])]:
                row = candidate(task)
                row["labels"]["expectedRoute"] = "database"
                row["labels"]["expectedDatabase"] = candidate()["labels"]["expectedDatabase"]
                row["labels"]["expectedDatabase"][field] = value
                report = self.check(fixture() + [row])
                self.assertTrue(report["inputValid"])
                self.assertIn("database-expectation-invalid", gaps(report))

    def test_routed_tolerance_and_negative_knowledge_use_existing_semantic_checks(self):
        row = candidate("multi-turn")
        row["labels"]["expectedDatabase"]["decimalComparison"] = "explicit-tolerance"
        report = self.check(fixture() + [row])
        self.assertTrue(report["inputValid"])
        self.assertIn("database-expectation-invalid", gaps(report))
        for task in ["intent", "multi-turn"]:
            row = candidate(task, outcome="refusal")
            row["labels"].pop("expectedDatabase", None)
            row["labels"]["expectedRoute"] = "knowledge"
            row["labels"]["expectedKnowledge"] = {
                "relevantDocumentIds": [" "], "relevantChunkIds": [" "],
                "requiredClaims": [" "], "evidenceInsufficient": True,
                "requiredDocumentVersions": {" ": "v1"},
            }
            report = self.check(fixture() + [row])
            self.assertTrue(report["inputValid"])
            self.assertIn("knowledge-expectation-invalid", gaps(report))

    def test_negative_outcomes_do_not_require_invented_results_or_versions(self):
        for task in sorted(validator.TASK_TYPES):
            for outcome in ["clarification", "refusal", "no-results", "insufficient-evidence"]:
                row = candidate(task, outcome=outcome)
                row["labels"].pop("expectedDatabase", None)
                row["labels"].pop("expectedKnowledge", None)
                if task == "kb" and outcome == "insufficient-evidence":
                    # B42 requires the block; its empty negative evidence is valid.
                    row["labels"]["expectedKnowledge"] = {
                        "relevantDocumentIds": [], "relevantChunkIds": [],
                        "requiredClaims": [], "evidenceInsufficient": True,
                    }
                report = self.check(fixture() + [row])
                with self.subTest(task=task, outcome=outcome):
                    self.assertTrue(report["inputValid"])
                    self.assertEqual(set(gaps(report)),
                                     {"holdout-total-shortfall", "holdout-db-shortfall", "holdout-kb-shortfall"})

    def test_explicit_negative_result_references_still_need_versions(self):
        db = candidate("db", outcome="no-results")
        db["labels"]["expectedDatabase"]["rows"] = []
        del db["labels"]["expectedDatabase"]["businessDefinitionVersion"]
        kb = candidate("kb", outcome="insufficient-evidence")
        kb["labels"]["expectedKnowledge"]["evidenceInsufficient"] = True
        del kb["labels"]["expectedKnowledge"]["requiredDocumentVersions"]
        report = self.check(fixture() + [db, kb])
        self.assertIn("database-business-version-missing", gaps(report))
        self.assertIn("knowledge-document-version-missing", gaps(report))
        self.assertNotIn("knowledge-answer-evidence-insufficient", gaps(report))

    def test_gap_counts_are_per_scenario_and_never_echo_business_content(self):
        rows = fixture() + [candidate("kb", i) for i in range(2)]
        marker = "PRIVATE_BUSINESS_MARKER"
        for index, row in enumerate(rows[-2:]):
            row["turns"][0]["text"] = marker + str(index)
            row["labels"]["expectedKnowledge"]["requiredDocumentVersions"] = {marker: " "}
        report = self.check(rows)
        self.assertEqual(gaps(report)["knowledge-document-version-missing"], 2)
        self.assertNotIn(marker, json.dumps(report))
        self.assertNotIn("TEST-KB", json.dumps(report))

    def test_parser_and_validation_failures_are_aggregated_without_echo(self):
        marker = "PRIVATE_INPUT_MARKER"
        for invalid in [b'\xff', ('{"' + marker + '":1,"' + marker + '":2}').encode(),
                        b'{"x":NaN}', b'{"x":', encoded([{"id": marker, marker: marker}])]:
            report = readiness.check_bytes(invalid)
            self.assertFalse(report["inputValid"])
            self.assertIsNone(report["counts"])
            self.assertNotIn(marker, json.dumps(report))
            self.assertEqual(report["datasetSha256"], hashlib.sha256(invalid).hexdigest())

    def test_snapshot_hash_includes_exact_bytes_and_api_rejects_mutable_inputs(self):
        data = encoded(fixture())
        for snapshot in [data, data + b"\n", data.replace(b"\n", b"\r\n")]:
            self.assertEqual(readiness.check_bytes(snapshot)["datasetSha256"], hashlib.sha256(snapshot).hexdigest())
        for value in [list(validator.load_bytes(data)[0]), bytearray(data), memoryview(data), None]:
            with self.assertRaises(TypeError):
                readiness.check_bytes(value)

    def invoke(self, args):
        output = io.StringIO()
        with redirect_stdout(output):
            code = readiness.main(args)
        return code, json.loads(output.getvalue())

    def test_cli_reads_once_and_exclusively_creates_matching_report(self):
        snapshot = encoded(ready_rows())
        with tempfile.TemporaryDirectory(prefix="b43-test-") as directory:
            destination = Path(directory) / "report.json"
            with patch.object(Path, "read_bytes", side_effect=[snapshot, AssertionError("second read")]) as reader:
                code, report = self.invoke(["input.jsonl", "--report", str(destination)])
            self.assertEqual(code, 0)
            self.assertEqual(reader.call_count, 1)
            self.assertEqual(report, json.loads(destination.read_text(encoding="utf-8")))
            self.assertEqual(report["datasetSha256"], hashlib.sha256(snapshot).hexdigest())

    def test_cli_hash_stays_bound_to_loaded_snapshot_when_file_changes(self):
        snapshot = encoded(fixture())
        original = readiness.check_bytes
        with tempfile.TemporaryDirectory(prefix="b43-test-") as directory:
            source = Path(directory) / "input.jsonl"
            source.write_bytes(snapshot)
            def change_after_read(data):
                source.write_bytes(b"changed test-only data")
                return original(data)
            with patch.object(readiness, "check_bytes", side_effect=change_after_read):
                code, report = self.invoke([str(source)])
            self.assertEqual(code, 1)
            self.assertTrue(report["inputValid"])
            self.assertEqual(report["datasetSha256"], hashlib.sha256(snapshot).hexdigest())

    def test_report_preserves_existing_input_output_and_hardlinks(self):
        with tempfile.TemporaryDirectory(prefix="b43-test-") as directory:
            source = Path(directory) / "input.jsonl"
            original = encoded(fixture())
            source.write_bytes(original)
            destination = Path(directory) / "existing.json"
            destination.write_bytes(b"existing test report")
            link = Path(directory) / "linked.json"
            link.hardlink_to(source)
            for target, expected in [(source, original), (destination, b"existing test report"), (link, original)]:
                code, report = self.invoke([str(source), "--report", str(target)])
                self.assertEqual(code, 1)
                self.assertIn("report-exists", gaps(report))
                self.assertEqual(target.read_bytes(), expected)
                self.assertEqual(source.read_bytes(), original)

    def test_report_preserves_symbolic_links_including_dangling_destination(self):
        with tempfile.TemporaryDirectory(prefix="b43-test-") as directory:
            source = Path(directory) / "input.jsonl"
            source.write_bytes(encoded(fixture()))
            original = source.read_bytes()
            for target_name in ["input.jsonl", "missing.jsonl"]:
                link = Path(directory) / (target_name + ".link")
                try:
                    link.symlink_to(Path(directory) / target_name)
                except (OSError, NotImplementedError):
                    self.skipTest("platform does not permit test symbolic links")
                code, report = self.invoke([str(source), "--report", str(link)])
                self.assertEqual(code, 1)
                self.assertIn("report-exists", gaps(report))
                self.assertTrue(link.is_symlink())
                self.assertEqual(source.read_bytes(), original)
                self.assertFalse((Path(directory) / "missing.jsonl").exists())

    def test_missing_input_and_report_write_errors_do_not_disclose_paths(self):
        with tempfile.TemporaryDirectory(prefix="b43-test-") as directory:
            missing = Path(directory) / "PRIVATE_PATH_MARKER"
            code, report = self.invoke([str(missing)])
            self.assertEqual(code, 1)
            self.assertIsNone(report["datasetSha256"])
            self.assertIn("input-read-error", report["validation"]["failureCodeCounts"])
            self.assertNotIn("PRIVATE_PATH_MARKER", json.dumps(report))
            snapshot = encoded(fixture())
            with patch.object(Path, "read_bytes", return_value=snapshot), \
                    patch.object(readiness, "_create_report", side_effect=OSError("PRIVATE_PATH_MARKER")):
                code, report = self.invoke(["input.jsonl", "--report", str(Path(directory) / "report.json")])
            self.assertEqual(code, 1)
            self.assertIn("report-write-error", gaps(report))
            self.assertNotIn("PRIVATE_PATH_MARKER", json.dumps(report))


if __name__ == "__main__":
    unittest.main()
