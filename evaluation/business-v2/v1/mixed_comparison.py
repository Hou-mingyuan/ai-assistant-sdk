"""Aggregate mixed-task observations without treating a partial execution as a complete one."""

from collections import Counter

from comparison_common import OUTCOMES, ROUTES, TERMINAL_FAILURES, _decode, compare_cases, run_cli
import db_comparison
from intent_comparison import sdk_decision
import kb_comparison
import readiness

OBSERVED_OUTCOMES = {"completed": OUTCOMES,
                     "needs-clarification": ("clarification", "insufficient-evidence"),
                     "no-evidence": ("insufficient-evidence",)}


def _bound_id(value):
    return isinstance(value, str) and 0 < len(value) <= 160 and value.isascii() and all(
        ch.isalnum() or ch in "-_.:" for ch in value)


def sdk_parent(case_id, scope, result, *, outcome=None, execution_id=None):
    """Project a TaskResult. Raw display text is never used to infer branch success."""
    if not isinstance(result, dict):
        raise ValueError("sdk-task-invalid")
    parent = sdk_decision(case_id, scope, result.get("decision"))
    if execution_id is not None:
        if not _bound_id(execution_id):
            raise ValueError("sdk-execution-id-invalid")
        parent["executionId"] = execution_id
    state = result.get("state")
    terminal = {"PARTIAL": "partial", "FAILED": "failed", "UNAVAILABLE": "unavailable"}
    if isinstance(state, str) and state in terminal and outcome is None:
        return {**parent, "status": terminal[state]}
    status = {"COMPLETED": "completed", "NEEDS_CLARIFICATION": "needs-clarification",
              "NO_EVIDENCE": "no-evidence"}.get(state) if isinstance(state, str) else None
    if status is None or outcome not in OBSERVED_OUTCOMES[status]:
        raise ValueError("sdk-terminal-outcome-unresolved")
    return {**parent, "status": status, "outcome": outcome}


def _parent(row, obs):
    if obs is None:
        return "missing-observation"
    status = obs.get("status")
    if status in (*TERMINAL_FAILURES, "unavailable") and set(obs) == {"id", "status"}:
        return status
    required = {"id", "status", "route", "scope"}
    if isinstance(status, str) and status in OBSERVED_OUTCOMES:
        required.add("outcome")
        if obs.get("outcome") not in OBSERVED_OUTCOMES[status]:
            return "observation-invalid"
    elif status not in (*TERMINAL_FAILURES, "partial", "unavailable"):
        return "observation-invalid"
    if (not required <= obs.keys() or obs.keys() - required - {"database", "knowledge", "executionId"}
            or obs["route"] not in ROUTES or not isinstance(obs["scope"], dict)):
        return "observation-invalid"
    if any(k in obs for k in ("executionId", "database", "knowledge")) and not _bound_id(obs.get("executionId")):
        return "execution-binding-invalid"
    if obs["scope"] != row.get("scope"):
        return "scope-mismatch"
    if obs["route"] != row["labels"]["expectedRoute"]:
        return "route-mismatch"
    return None


def _component(row, raw, obs, task):
    name, target = ("database", "expectedDatabase") if task == "db" else ("knowledge", "expectedKnowledge")
    if name not in obs:
        return "missing-observation" if row["labels"]["expectedOutcome"] == "answer" else "not-required"
    child = obs[name]
    if (not isinstance(child, dict) or child.get("id") != row["id"]
            or child.get("parentExecutionId") != obs["executionId"]):
        return "component-binding-invalid"
    child = {k: v for k, v in child.items() if k != "parentExecutionId"}
    if child.get("status") in ("skipped", "unverified") and set(child) == {"id", "status"}:
        return child["status"]
    if row["labels"]["expectedOutcome"] != "answer":
        # The contract gives no independent child terminal outcomes for a negative mixed case.
        return "no-component-target"
    labels = {"expectedRoute": name, "expectedOutcome": "answer"}
    if target in row["labels"]:
        labels[target] = row["labels"][target]
    projected = {**row, "taskType": task, "labels": labels}
    if task == "kb":
        return kb_comparison.compare_reference_case(projected, child, Counter())
    if readiness._candidate_gaps(projected):
        return "reference-incomplete"
    # The DB scorer needs the exact numeric lexemes, not B42's parsed floats.
    exact = _decode(raw)["labels"][target]
    projected["labels"] = {**labels, target: exact}
    return db_comparison._case(projected, child)


def compare(dataset, observations):
    database, knowledge = Counter(), Counter()

    def classify(row, raw, obs):
        parent = _parent(row, obs)
        if parent is not None:
            # Even when no component can be attributed, retain both component denominators.
            db = kb = "missing-observation" if parent in (*TERMINAL_FAILURES, "unavailable") else parent
        else:
            db = _component(row, raw, obs, "db")
            kb = _component(row, raw, obs, "kb")
        database[db] += 1
        knowledge[kb] += 1
        if readiness._candidate_gaps(row):
            return "reference-incomplete"
        if parent is not None:
            return parent
        if obs["status"] not in OBSERVED_OUTCOMES:
            return obs["status"]
        expected = row["labels"]["expectedOutcome"]
        if obs["outcome"] != expected:
            return "outcome-mismatch"
        if expected != "answer":
            if "component-binding-invalid" in (db, kb):
                return "component-binding-invalid"
            return "negative-outcome-only"
        if db == "table-matched" and kb == "reference-coverage-complete":
            return "both-component-checks-agree"
        return "component-checks-incomplete"

    report = compare_cases(dataset, observations, "mixed", classify,
                           extra_statuses=("partial", "unavailable", "needs-clarification", "no-evidence"),
                           unique_execution_ids=True)
    report["componentCounts"] = ({"database": dict(sorted(database.items())),
                                  "knowledge": dict(sorted(knowledge.items()))}
                                 if report["inputValid"] else None)
    report["combinedConclusionSupport"] = "unverified"
    return report


if __name__ == "__main__":
    raise SystemExit(run_cli(compare, __doc__))
