"""Shared offline cohort selection, observation binding and aggregate-only report I/O."""

import argparse
from collections import Counter
from decimal import Decimal, InvalidOperation
import hashlib
import io
import json
from pathlib import Path
import sys

import readiness
import validator


def _decode(data):
    return json.loads(data, object_pairs_hook=validator._unique_object,
                      parse_constant=validator._reject_constant, parse_float=Decimal)


TERMINAL_FAILURES = ("failed", "timeout", "cancelled", "unsupported")
OUTCOMES = ("answer", "clarification", "refusal", "no-results", "insufficient-evidence")
ROUTES = ("chat", "database", "knowledge", "hybrid", "clarify", "form", "page")


def compare_cases(dataset, observations, task_type, classify, *, extra_statuses=(),
                  unique_execution_ids=False, snapshot_bindings=None):
    if not isinstance(dataset, bytes) or not isinstance(observations, bytes):
        raise TypeError("immutable input required")
    digest = hashlib.sha256(dataset).hexdigest()
    result = {"schemaVersion": f"{task_type}-comparison-v1", "datasetSha256": digest,
              "observationsSha256": hashlib.sha256(observations).hexdigest(),
              "inputValid": False, "eligibleCases": None, "caseCounts": None,
              "qualityClaim": "none", "acceptanceReady": False}
    rows, failures = validator.load_bytes(dataset)
    if failures or validator.validate_records(rows):
        return dict(result, gap="dataset-invalid")
    cases = {line: r for line, r in rows if r["split"] == "holdout" and r["taskType"] == task_type
             and r["provenance"]["source"] in readiness.APPROVED_SOURCES}
    eligible_ids = {row["id"] for row in cases.values()}
    result["eligibleCases"] = len(cases)
    try:
        envelope = _decode(observations.decode("utf-8"))
        bindings = snapshot_bindings or {}
        if (not isinstance(envelope, dict) or set(envelope) != {"datasetSha256", "cases", *bindings}
                or not isinstance(envelope["cases"], list)):
            return dict(result, gap="observation-envelope-invalid")
        if envelope["datasetSha256"] != digest:
            return dict(result, gap="dataset-binding-mismatch")
        if any(envelope[name] != expected for name, expected in bindings.items()):
            return dict(result, gap="reference-binding-mismatch")
        index = {}
        executions = set()
        for obs in envelope["cases"]:
            if not isinstance(obs, dict) or not isinstance(obs.get("id"), str):
                return dict(result, gap="observation-id-invalid")
            key = obs["id"]
            if key not in eligible_ids or key in index:
                return dict(result, gap="observation-id-conflict")
            execution = obs.get("executionId")
            if unique_execution_ids and isinstance(execution, str):
                if execution in executions:
                    return dict(result, gap="observation-execution-conflict")
                executions.add(execution)
            index[key] = obs
        counts = Counter()
        statuses = Counter()
        expected_outcomes = Counter()
        # Match B42's LF-only record boundaries. Original bytes preserve DB decimal
        # lexemes; iterating avoids retaining a second decoded copy of every line.
        for line, raw in enumerate(io.BytesIO(dataset), 1):
            if line not in cases:
                continue
            row = cases[line]
            obs = index.get(row["id"])
            status = obs.get("status") if obs is not None else "missing"
            statuses[status if status in (*TERMINAL_FAILURES, "completed", *extra_statuses) else
                     ("missing" if obs is None else "invalid")] += 1
            expected_outcomes[row["labels"]["expectedOutcome"]] += 1
            code = classify(row, raw, obs)
            counts[code] += 1
    except (ValueError, RecursionError, InvalidOperation):
        return dict(result, gap="comparison-input-invalid")
    return dict(result, inputValid=True, caseCounts=dict(sorted(counts.items())),
                observationStatuses=dict(sorted(statuses.items())),
                expectedOutcomes=dict(sorted(expected_outcomes.items())))


def run_cli(compare, description):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("dataset", type=Path)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    try:
        result = compare(args.dataset.read_bytes(), sys.stdin.buffer.read())
    except OSError:
        result = {"inputValid": False, "gap": "input-read-error", "qualityClaim": "none", "acceptanceReady": False}
    if args.report:
        try:
            with readiness._create_report(args.report) as handle:
                json.dump(result, handle, indent=2)
                handle.write("\n")
        except OSError:
            print(json.dumps({"gap": "report-write-error", "qualityClaim": "none", "acceptanceReady": False}))
            return 1
    print(json.dumps(result))
    return 0 if result["inputValid"] else 1
