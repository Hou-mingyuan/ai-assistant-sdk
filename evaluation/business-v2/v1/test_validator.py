from contextlib import redirect_stdout
import copy
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import validator
from validator import load, load_bytes, main, report, validate_records


ROOT = Path(__file__).parent


def synthetic_token():
    """Build a value matching the token detector without storing a credential."""
    return "-".join(("sk", "test", "x" * 16))


class BusinessV2ValidatorTest(unittest.TestCase):
    def test_example_fixture_is_valid(self):
        rows, failures = load(ROOT / "examples.jsonl")
        self.assertEqual(failures, [])
        failures = validate_records(rows)
        if validator._iana_timezones() is None:
            self.assertEqual(len(failures), 5)
            self.assertEqual({item.code for item in failures}, {"timezone-database-unavailable"})
        else:
            self.assertEqual(failures, [])

    def test_rejects_cross_split_group_and_document_leakage(self):
        rows, parse_failures = load(ROOT / "examples.jsonl")
        self.assertFalse(parse_failures)
        row = json.loads((ROOT / "examples.jsonl").read_text(encoding="utf-8").splitlines()[0])
        row["id"] = "EX-DB-002"
        row["split"] = "holdout"
        rows.append((99, row))
        failures = validate_records(rows)
        codes = {failure.code for failure in failures}
        self.assertIn("scenario-split-leak", codes)
        self.assertIn("document-split-leak", codes)

    def test_rejects_single_reviewer_and_secret(self):
        row = {
            "schemaVersion": "business-v2.1", "id": "BAD-001", "taskType": "intent", "split": "train",
            "scenarioGroup": "bad-secret", "turns": [{"role": "user", "text": "api_key=" + synthetic_token()}],
            "labels": {"expectedRoute": "chat", "expectedOutcome": "answer", "reviewers": ["one"], "adjudication": "agree"},
            "provenance": {"source": "synthetic-authored", "reviewedOn": "2026-12-08", "sanitized": True, "consentOrApprovalRef": "synthetic:bad", "authoringRevision": "v1"},
            "scope": {"fixtureTenant": "fixture-a", "fixturePrincipal": "reader-a", "authorizationVersion": "auth-v1", "businessTimezone": "Asia/Shanghai", "asOf": "2026-12-08T00:00:00Z"},
        }
        failures = validate_records([(1, row)])
        codes = {failure.code for failure in failures}
        self.assertIn("reviewers", codes)
        self.assertIn("sensitive-content", codes)
        self.assertIn("task-type-coverage", codes)

    def test_invalid_json_is_preserved_as_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "bad.jsonl"
            path.write_text('{"id":\n', encoding="utf-8")
            _, failures = load(path)
            self.assertEqual(len(failures), 1)
            self.assertEqual(failures[0].code, "invalid-json")

    def fixture(self):
        rows, failures = load(ROOT / "examples.jsonl")
        self.assertFalse(failures)
        # UTC requires no platform TZDB. Do not change the checked-in IANA examples.
        for _, row in rows:
            row["scope"]["businessTimezone"] = "UTC"
        return rows

    def codes(self, rows):
        return {failure.code for failure in validate_records(rows)}

    def test_utc_fixture_is_valid_without_tzdb(self):
        with patch.object(validator, "_iana_timezones", return_value=None):
            self.assertEqual(validate_records(self.fixture()), [])

    def test_scope_is_optional_but_all_its_fields_are_required_when_present(self):
        rows = self.fixture()
        for _, row in rows:
            del row["scope"]
        self.assertEqual(validate_records(rows), [])
        for key in self.fixture()[0][1]["scope"]:
            rows = self.fixture()
            del rows[0][1]["scope"][key]
            with self.subTest(key=key):
                self.assertIn("schema-required", self.codes(rows))

    def test_unknown_properties_rejected_at_all_closed_object_levels(self):
        paths = [(), ("turns", 0), ("labels",), ("provenance",), ("scope",),
                 ("labels", "expectedDatabase"), ("labels", "expectedKnowledge")]
        for path in paths:
            rows = self.fixture()
            obj = rows[4][1]
            for key in path:
                obj = obj[key]
            obj[synthetic_token()] = "private value"
            with self.subTest(path=path):
                failures = validate_records(rows)
                self.assertIn("schema-additionalProperties", {item.code for item in failures})
                self.assertNotIn(synthetic_token(), json.dumps([item.as_dict() for item in failures]))

    def test_required_properties_rejected_at_all_object_levels(self):
        schema = json.loads((ROOT / "schema.json").read_text(encoding="utf-8"))
        targets = [
            ((), schema),
            (("turns", 0), schema["properties"]["turns"]["items"]),
            (("labels",), schema["properties"]["labels"]),
            (("provenance",), schema["properties"]["provenance"]),
            (("scope",), schema["properties"]["scope"]),
            (("labels", "expectedDatabase"), schema["$defs"]["database"]),
            (("labels", "expectedKnowledge"), schema["$defs"]["knowledge"]),
        ]
        for path, shape in targets:
            for missing in shape["required"]:
                rows = self.fixture()
                obj = rows[4][1]
                for key in path:
                    obj = obj[key]
                del obj[missing]
                with self.subTest(path=path, missing=missing):
                    self.assertIn("schema-required", self.codes(rows))

    def test_enums_and_constants_reject_bad_values_and_shapes(self):
        paths = [("schemaVersion",), ("taskType",), ("split",), ("turns", 0, "role"),
                 ("labels", "expectedRoute"), ("labels", "expectedOutcome"),
                 ("labels", "adjudication"), ("provenance", "source"),
                 ("provenance", "sanitized"), ("labels", "expectedDatabase", "decimalComparison")]
        for path in paths:
            for bad in [None, True, 1, "unknown", [], {}]:
                if path == ("provenance", "sanitized") and bad is True:
                    bad = False
                rows = self.fixture()
                obj = rows[4][1]
                for key in path[:-1]:
                    obj = obj[key]
                obj[path[-1]] = bad
                with self.subTest(path=path, bad=bad):
                    self.assertTrue({"schema-enum", "schema-const"} & self.codes(rows))

    def test_array_string_number_and_boolean_types_are_enforced(self):
        paths = [("id",), ("turns",), ("turns", 0, "text"), ("turns", 0, "redactionApplied"),
                 ("labels", "requiredSlots"), ("labels", "clarificationSlots"), ("labels", "reviewers"),
                 ("labels", "expectedDatabase", "columns"), ("labels", "expectedDatabase", "rows"),
                 ("labels", "expectedDatabase", "rowOrderMatters"),
                 ("labels", "expectedDatabase", "absoluteTolerance"),
                 ("labels", "expectedKnowledge", "forbiddenClaims"),
                 ("labels", "expectedKnowledge", "requiredDocumentVersions"),
                 ("labels", "expectedKnowledge", "evidenceInsufficient"), ("scope",)]
        for path in paths:
            rows = self.fixture()
            obj = rows[4][1]
            for key in path[:-1]:
                obj = obj[key]
            obj[path[-1]] = None
            with self.subTest(path=path):
                self.assertIn("schema-type", self.codes(rows))
        rows = self.fixture()
        rows[0][1]["labels"]["expectedDatabase"]["absoluteTolerance"] = True
        self.assertIn("schema-type", self.codes(rows))
        rows[0][1]["provenance"]["sanitized"] = 1
        self.assertIn("schema-const", self.codes(rows))

    def test_patterns_and_string_limits(self):
        bad_fields = {
            ("id",): "xx", ("scenarioGroup",): "Bad Group", ("documentGroup",): "x",
            ("provenance", "reviewedOn"): "2026-2-03", ("provenance", "consentOrApprovalRef"): "synthetic:x",
            ("provenance", "authoringRevision"): "", ("provenance", "sourceHash"): "A" * 64,
            ("scope", "fixtureTenant"): "a", ("scope", "fixturePrincipal"): "BAD",
            ("scope", "authorizationVersion"): "", ("labels", "adjudicator"): "x",
        }
        for path, bad in bad_fields.items():
            rows = self.fixture()
            obj = rows[0][1]
            for key in path[:-1]:
                obj = obj[key]
            obj[path[-1]] = bad
            with self.subTest(path=path):
                self.assertIn("schema-pattern", self.codes(rows))
        for text, code in [("", "schema-minLength"), ("x" * 12001, "schema-maxLength")]:
            rows = self.fixture()
            rows[0][1]["turns"][0]["text"] = text
            self.assertIn(code, self.codes(rows))

    def test_counts_unique_reviewers_and_item_patterns(self):
        for count, code in [(0, "schema-minItems"), (13, "schema-maxItems")]:
            rows = self.fixture()
            rows[0][1]["turns"] = [{"role": "user", "text": "test"}] * count
            self.assertIn(code, self.codes(rows))
        for reviewers, code in [(["aa"], "schema-minItems"), (["aa", "aa", "bb"], "schema-uniqueItems"),
                                (["a", "bb"], "schema-pattern"), ([{}, []], "schema-type")]:
            rows = self.fixture()
            rows[0][1]["labels"]["reviewers"] = reviewers
            self.assertIn(code, self.codes(rows))

    def test_line_break_does_not_create_a_second_reviewer(self):
        rows = self.fixture()
        rows[2][1]["labels"]["reviewers"] = ["reviewer_a", "reviewer_a\n"]
        self.assertIn("schema-pattern", self.codes(rows))

    def test_rejects_trailing_line_break_in_approval_and_scope(self):
        for section, key in (("provenance", "consentOrApprovalRef"), ("scope", "fixtureTenant")):
            with self.subTest(field=key):
                rows = self.fixture()
                rows[2][1][section][key] += "\n"
                self.assertIn("schema-pattern", self.codes(rows))

    def test_optional_nested_fields_still_follow_schema(self):
        cases = [("requiredSlots", [1]), ("clarificationSlots", [False])]
        for key, bad in cases:
            rows = self.fixture()
            rows[2][1]["labels"][key] = bad
            self.assertIn("schema-type", self.codes(rows))
        rows = self.fixture()
        rows[2][1]["labels"]["expectedDatabase"] = {"columns": [""], "rows": [[{}]],
            "rowOrderMatters": "yes", "decimalComparison": "explicit-tolerance", "absoluteTolerance": -1}
        self.assertTrue({"schema-type", "schema-minimum", "schema-minLength"} <= self.codes(rows))
        for key, bad in [("forbiddenClaims", [""]), ("requiredDocumentVersions", {"secret-key": ""})]:
            rows = self.fixture()
            rows[1][1]["labels"]["expectedKnowledge"][key] = bad
            self.assertIn("schema-minLength", self.codes(rows))

    def test_database_scalar_union_and_legacy_decimal_constraints(self):
        rows = self.fixture()
        database = rows[0][1]["labels"]["expectedDatabase"]
        database.update(columns=["a", "b", "c", "d"], rows=[[None, True, 1.25, "12.30"]],
                        decimalComparison="explicit-tolerance", absoluteTolerance=0)
        self.assertEqual(validate_records(rows), [])
        database["decimalComparison"] = "exact-decimal-string"
        self.assertIn("database-decimal", self.codes(rows))
        database["rows"] = [["a"]]
        self.assertIn("database-width", self.codes(rows))
        database["decimalComparison"] = "explicit-tolerance"
        del database["absoluteTolerance"]
        self.assertIn("database-tolerance", self.codes(rows))

    def test_malformed_nested_shapes_never_crash_validation_or_report(self):
        paths = [("turns",), ("turns", 0), ("turns", 0, "text"), ("labels",),
                 ("labels", "reviewers"), ("labels", "expectedDatabase", "rows"),
                 ("labels", "expectedDatabase", "rows", 0), ("provenance",), ("scope",)]
        for path in paths:
            for bad in [None, False, 7, "text", [], {}, [None, 4, {}, []]]:
                rows = self.fixture()
                obj = rows[0][1]
                for key in path[:-1]:
                    obj = obj[key]
                obj[path[-1]] = copy.deepcopy(bad)
                with self.subTest(path=path, bad=bad):
                    failures = validate_records(rows)
                    payload = report(ROOT / "examples.jsonl", failures, rows)
                    json.dumps(payload, allow_nan=False)

    def test_non_object_records_do_not_break_other_row_duplicate_checks(self):
        rows = self.fixture()
        for index, value in enumerate([None, [], 2, True, "private-value"], 100):
            rows.append((index, value))
        duplicate = copy.deepcopy(rows[0][1])
        rows.append((200, duplicate))
        failures = validate_records(rows)
        self.assertTrue({"record-shape", "duplicate-id", "duplicate-scenario-group", "duplicate-question"}
                        <= {failure.code for failure in failures})
        self.assertFalse(report(ROOT / "examples.jsonl", failures, rows)["valid"])

    def test_malformed_api_entries_do_not_crash_report(self):
        rows = [None, False, 2, "private value", {}, [], (), (1,), (1, 2, 3)]
        failures = validate_records(rows)
        self.assertTrue(failures)
        self.assertFalse(report(ROOT / "examples.jsonl", failures, rows)["valid"])

    def test_shared_user_turn_with_different_followups_leaks_across_splits(self):
        rows = self.fixture()
        rows[0][1]["turns"] = [
            {"role": "user", "text": "SHARED   first question"},
            {"role": "assistant", "text": "clarify"},
            {"role": "user", "text": "train followup"},
        ]
        rows[2][1]["turns"] = [
            {"role": "user", "text": " shared first QUESTION "},
            {"role": "assistant", "text": "clarify"},
            {"role": "user", "text": "holdout followup"},
        ]
        self.assertEqual(self.codes(rows), {"question-split-leak"})

    def test_shared_user_turn_across_same_split_scenarios_is_duplicate(self):
        rows = self.fixture()
        shared = rows[0][1]["turns"][0]["text"]
        rows[3][1]["turns"][0]["text"] = shared
        self.assertEqual(self.codes(rows), {"duplicate-question"})

    def test_repeated_user_turn_within_one_scenario_is_allowed(self):
        rows = self.fixture()
        rows[3][1]["turns"] = [
            {"role": "user", "text": "repeat within this scenario"},
            {"role": "assistant", "text": "clarify"},
            {"role": "user", "text": " REPEAT  within this scenario "},
        ]
        self.assertEqual(validate_records(rows), [])

    def test_scope_rejects_naive_invalid_dates_and_invalid_offsets(self):
        for value in ["2026-12-08", "2026-12-08T00:00:00", "2026-02-30T00:00:00Z",
                      "2026-12-08 00:00:00Z", "20261208T000000Z", "2026-12-08T00:00:00+08:99",
                      "2026-12-08T00:00:00+24:00", "2026-12-08T24:00:00Z", None, [], {}]:
            rows = self.fixture()
            rows[0][1]["scope"]["asOf"] = value
            with self.subTest(value=value):
                self.assertTrue({"schema-format", "schema-type"} & self.codes(rows))
        for value in ["2026-12-08T00:00:00Z", "2026-12-08T00:00:00+08:00", "2026-12-08t00:00:00.25z"]:
            rows = self.fixture()
            rows[0][1]["scope"]["asOf"] = value
            self.assertEqual(validate_records(rows), [])

    def test_iana_tzdb_absence_and_bad_zone_are_distinct(self):
        rows = self.fixture()
        rows[0][1]["scope"]["businessTimezone"] = "Asia/Shanghai"
        with patch.object(validator, "_iana_timezones", return_value=None):
            self.assertEqual(self.codes(rows), {"timezone-database-unavailable"})
        rows[0][1]["scope"]["businessTimezone"] = "Not/A_Zone"
        with patch.object(validator, "_iana_timezones", return_value=frozenset({"UTC", "Asia/Shanghai"})):
            self.assertEqual(self.codes(rows), {"business-timezone"})
        rows[0][1]["scope"]["businessTimezone"] = "UTC"
        with patch.object(validator, "_iana_timezones", return_value=None):
            self.assertEqual(validate_records(rows), [])

    def test_calendar_date_and_legacy_semantics_are_preserved(self):
        cases = [("review-date", lambda row: row["provenance"].update(reviewedOn="2026-02-30")),
                 ("adjudicator", lambda row: row["labels"].update(adjudication="adjudicated")),
                 ("provenance-ref", lambda row: row["provenance"].update(consentOrApprovalRef="approval:example")),
                 ("db-route", lambda row: row["labels"].update(expectedRoute="chat")),
                 ("database-columns", lambda row: row["labels"]["expectedDatabase"].update(columns=[]))]
        for code, change in cases:
            rows = self.fixture()
            change(rows[0][1])
            self.assertIn(code, self.codes(rows))
        rows = self.fixture()
        rows[3][1]["turns"] = [{"role": "user", "text": "one only"}]
        self.assertIn("multi-turn", self.codes(rows))

    def test_duplicate_json_keys_rejected_recursively_without_echo(self):
        for text in ['{"secret-key":1,"secret-key":2}', '{"nested":{"x":1,"\\u0078":2}}']:
            with tempfile.TemporaryDirectory() as directory:
                path = Path(directory) / "input.jsonl"
                path.write_text(text, encoding="utf-8")
                rows, failures = load(path)
                self.assertEqual(rows, [])
                self.assertEqual([item.code for item in failures], ["duplicate-json-key"])
                self.assertNotIn("secret-key", json.dumps([item.as_dict() for item in failures]))

    def test_non_finite_json_numbers_and_overflow_are_rejected(self):
        for constant in ["NaN", "Infinity", "-Infinity", "1e9999", "-1e9999"]:
            with tempfile.TemporaryDirectory() as directory:
                path = Path(directory) / "input.jsonl"
                path.write_text('{"value":' + constant + '}', encoding="utf-8")
                rows, failures = load(path)
                self.assertEqual(rows, [])
                self.assertEqual([item.code for item in failures], ["non-finite-number"])
        for value in [float("nan"), float("inf"), -float("inf")]:
            rows = self.fixture()
            rows[0][1]["labels"]["expectedDatabase"]["absoluteTolerance"] = value
            self.assertIn("non-finite-number", self.codes(rows))

    def test_errors_and_report_never_echo_id_key_value_or_input_path(self):
        secret = "PRIVATE_CREDENTIAL_MARKER"
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / (secret + ".jsonl")
            records = [{"id": secret, secret: secret, "taskType": [secret], "split": {secret: secret}},
                       {"labels": {"expectedKnowledge": {"requiredDocumentVersions": {secret: None}}}}]
            path.write_text("\n".join(json.dumps(row) for row in records) + '\n{"' + secret + '":\n', encoding="utf-8")
            output = io.StringIO()
            with redirect_stdout(output):
                exit_code = main([str(path)])
            self.assertEqual(exit_code, 1)
            self.assertNotIn(secret, output.getvalue())
            payload = json.loads(output.getvalue())
            self.assertEqual(payload["dataset"], "<input>")
            self.assertEqual(payload["taskCounts"], {})
            self.assertEqual(payload["splitCounts"], {})
            self.assertTrue(all(item["id"].startswith("line-") or item["id"] == "<dataset>" for item in payload["failures"]))

    def test_sensitive_dynamic_document_keys_are_scanned_without_echo(self):
        for secret in ("@".join(("reviewer", "example.invalid")), synthetic_token()):
            rows = self.fixture()
            rows[1][1]["labels"]["expectedKnowledge"]["requiredDocumentVersions"] = {secret: "version-a"}
            failures = validate_records(rows)
            self.assertIn("sensitive-content", {failure.code for failure in failures})
            self.assertNotIn(secret, json.dumps(report(ROOT / "examples.jsonl", failures, rows)))

    def test_large_integer_and_deep_json_errors_are_sanitized(self):
        for text in ["[" * 1100 + "0" + "]" * 1100, "9" * 5000]:
            with tempfile.TemporaryDirectory() as directory:
                path = Path(directory) / "input.jsonl"
                path.write_text(text, encoding="utf-8")
                rows, failures = load(path)
                failures.extend(validate_records(rows))
                self.assertTrue(failures)
                json.dumps(report(path, failures, rows), allow_nan=False)
        deep = None
        for _ in range(150):
            deep = [deep]
        self.assertIn("json-depth", self.codes([(1, {"unexpected": deep})]))

    def test_invalid_utf8_and_missing_input_are_structured_failures(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "input.jsonl"
            path.write_bytes(b"\xff")
            self.assertEqual(load(path)[1][0].code, "invalid-encoding")
            missing = Path(directory) / "private-missing-path"
            output = io.StringIO()
            with redirect_stdout(output):
                self.assertEqual(main([str(missing)]), 1)
            self.assertNotIn("private-missing-path", output.getvalue())
            self.assertIn("input-read-error", output.getvalue())
            self.assertIsNone(json.loads(output.getvalue())["datasetSha256"])

    def test_report_write_error_is_sanitized(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "input.jsonl"
            path.write_text("\n".join(json.dumps(row) for _, row in self.fixture()), encoding="utf-8")
            output = io.StringIO()
            with patch.object(validator, "_create_report", side_effect=OSError("secret write path")):
                with redirect_stdout(output):
                    self.assertEqual(main([str(path), "--report", str(Path(directory) / "report.json")]), 1)
            self.assertNotIn("secret write path", output.getvalue())
            self.assertIn("report-write-error", output.getvalue())

    def test_report_hash_uses_loaded_bytes_even_when_input_changes(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "input.jsonl"
            original = "\n".join(json.dumps(row) for _, row in self.fixture()).encode("utf-8")
            path.write_bytes(original)
            rows, failures = load(path)
            failures.extend(validate_records(rows))
            path.write_bytes(b"changed input")
            payload = report(path, failures, rows)
            self.assertTrue(payload["valid"])
            self.assertEqual(payload["datasetSha256"], hashlib.sha256(original).hexdigest())
            self.assertIsNone(report(path, failures, list(rows))["datasetSha256"])

    def test_cli_reads_input_exactly_once_and_exclusively_creates_report(self):
        original = "\n".join(json.dumps(row) for _, row in self.fixture()).encode("utf-8")
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "new-report.json"
            with patch.object(Path, "read_bytes", side_effect=[original, AssertionError("second read")]) as reader:
                output = io.StringIO()
                with redirect_stdout(output):
                    self.assertEqual(main(["input.jsonl", "--report", str(destination)]), 0)
                self.assertEqual(reader.call_count, 1)
            self.assertEqual(json.loads(destination.read_text(encoding="utf-8")), json.loads(output.getvalue()))
            self.assertEqual(json.loads(output.getvalue())["datasetSha256"], hashlib.sha256(original).hexdigest())

    def test_report_never_overwrites_input_or_existing_report(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "input.jsonl"
            original = "\n".join(json.dumps(row) for _, row in self.fixture()).encode("utf-8")
            source.write_bytes(original)
            destination = Path(directory) / "existing.json"
            destination.write_bytes(b"existing report")
            for target, expected in [(source, original), (destination, b"existing report")]:
                output = io.StringIO()
                with redirect_stdout(output):
                    self.assertEqual(main([str(source), "--report", str(target)]), 1)
                self.assertIn("report-exists", output.getvalue())
                self.assertEqual(target.read_bytes(), expected)
                self.assertEqual(source.read_bytes(), original)

    def test_report_refuses_hard_link_to_input(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "input.jsonl"
            original = "\n".join(json.dumps(row) for _, row in self.fixture()).encode("utf-8")
            source.write_bytes(original)
            destination = Path(directory) / "linked-report.json"
            destination.hardlink_to(source)
            output = io.StringIO()
            with redirect_stdout(output):
                self.assertEqual(main([str(source), "--report", str(destination)]), 1)
            self.assertIn("report-exists", output.getvalue())
            self.assertEqual(source.read_bytes(), original)
            self.assertEqual(destination.read_bytes(), original)

    def test_report_refuses_dangling_symlink(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "input.jsonl"
            source.write_bytes("\n".join(json.dumps(row) for _, row in self.fixture()).encode("utf-8"))
            destination = Path(directory) / "dangling-report.json"
            target = Path(directory) / "outside.json"
            try:
                destination.symlink_to(target)
            except (OSError, NotImplementedError) as error:
                self.skipTest(f"symlink creation unavailable: {type(error).__name__}")
            output = io.StringIO()
            with redirect_stdout(output):
                self.assertEqual(main([str(source), "--report", str(destination)]), 1)
            self.assertIn("report-exists", output.getvalue())
            self.assertFalse(target.exists())

    def test_jsonl_preserves_unicode_line_separators_inside_strings(self):
        rows = self.fixture()
        rows[0][1]["turns"][0]["text"] = "question\u2028still same JSON record\u2029end"
        original = "\n".join(json.dumps(row, ensure_ascii=False) for _, row in rows).encode("utf-8")
        loaded, failures = load_bytes(original)
        self.assertEqual(len(loaded), 5)
        self.assertEqual(failures + validate_records(loaded), [])


if __name__ == "__main__":
    unittest.main()
