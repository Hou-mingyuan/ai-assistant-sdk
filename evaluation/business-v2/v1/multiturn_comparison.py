"""Offline comparison of ordered user turns against a separately frozen expectation snapshot."""

import argparse
from collections import Counter
from datetime import datetime
from decimal import InvalidOperation
import hashlib
import hmac
import json
from pathlib import Path
import re
import sys

from comparison_common import OUTCOMES, ROUTES, TERMINAL_FAILURES, _decode, compare_cases
import readiness


REF = re.compile(r"[0-9a-f]{64}")
RUN_ID = re.compile(r"[A-Za-z0-9_.:-]{1,160}")
TRANSITIONS = ("start", "retain", "refine", "reset")
CHECKPOINT_KEYS = {"turn", "transition", "route", "outcome", "stateRef", "slotKeys"}
CHECKPOINT_KEYS_WITH_AS_OF = CHECKPOINT_KEYS | {"asOf"}
MAX_AS_OF_FRACTION_DIGITS = 100


def _instant(value):
    """Return an exact UTC instant without losing fractional-second digits."""
    match = (re.fullmatch(
        r"[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}"
        r"(?P<fraction>\.[0-9]+)?(?P<zone>[Zz]|[+-][0-9]{2}:[0-9]{2})", value)
             if isinstance(value, str) else None)
    if match is None:
        return None
    normalized = value[:-1] + "+00:00" if value[-1] in "Zz" else value
    try:
        parsed = datetime.fromisoformat(normalized)
    except (ValueError, OverflowError):
        return None
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        return None
    offset = parsed.utcoffset()
    offset_seconds = offset.days * 86400 + offset.seconds
    whole_seconds = (parsed.toordinal() * 86400 + parsed.hour * 3600
                     + parsed.minute * 60 + parsed.second - offset_seconds)
    fraction = (match.group("fraction") or "")[1:]
    if len(fraction) > MAX_AS_OF_FRACTION_DIGITS:
        return None
    return whole_seconds, fraction if "." in value else ""


def _same_instant(left, right):
    parsed_left, parsed_right = _instant(left), _instant(right)
    if parsed_left is None or parsed_right is None:
        return False
    if parsed_left[0] != parsed_right[0]:
        return False
    width = max(len(parsed_left[1]), len(parsed_right[1]))
    return parsed_left[1].ljust(width, "0") == parsed_right[1].ljust(width, "0")


def _instant_before(left, right):
    parsed_left, parsed_right = _instant(left), _instant(right)
    if parsed_left is None or parsed_right is None:
        return False
    if parsed_left[0] != parsed_right[0]:
        return parsed_left[0] < parsed_right[0]
    width = max(len(parsed_left[1]), len(parsed_right[1]))
    return parsed_left[1].ljust(width, "0") < parsed_right[1].ljust(width, "0")


def project_slots(slots, key):
    """Fingerprint a host's canonical effective business slots in memory."""
    if not isinstance(key, bytes) or len(key) < 32:
        raise ValueError("state-key-invalid")
    if not isinstance(slots, dict) or not all(isinstance(k, str) and k.strip()
                                               and isinstance(v, str) for k,v in slots.items()):
        raise ValueError("state-slots-invalid")
    # ASCII escapes make the serialization independent of the host encoding.
    raw = json.dumps(slots, sort_keys=True, ensure_ascii=True, separators=(",", ":")).encode("ascii")
    fingerprint = hmac.new(key, b"business-multiturn-state-v1\0" + raw, hashlib.sha256).hexdigest()
    return {"slotKeys": sorted(slots), "stateRef": fingerprint}


def _slot_keys(value):
    return (isinstance(value, list) and all(isinstance(k, str) and k.strip() for k in value)
            and len(set(value)) == len(value))


def _expected(checkpoints, size, labels, scope):
    if not isinstance(checkpoints, list) or len(checkpoints) != size:
        return False
    uses_as_of = any(isinstance(point, dict) and "asOf" in point for point in checkpoints)
    if uses_as_of and not isinstance(scope, dict):
        return False
    previous_as_of = None
    for i, point in enumerate(checkpoints, 1):
        if (not isinstance(point, dict) or set(point) != (CHECKPOINT_KEYS_WITH_AS_OF if uses_as_of else CHECKPOINT_KEYS)
                or type(point["turn"]) is not int or point["turn"] != i
                or point["transition"] not in TRANSITIONS or (i == 1) != (point["transition"] == "start")
                or point["route"] not in ROUTES or point["outcome"] not in OUTCOMES
                or not _slot_keys(point["slotKeys"])
                or not isinstance(point["stateRef"], str) or not REF.fullmatch(point["stateRef"])):
            return False
        if uses_as_of:
            current_as_of = _instant(point["asOf"])
            if current_as_of is None or (previous_as_of is not None
                                         and _instant_before(point["asOf"], previous_as_of)):
                return False
            previous_as_of = point["asOf"]
            if i == 1 and not _same_instant(point["asOf"], scope.get("asOf")):
                return False
        if point["transition"] == "retain" and (point["stateRef"] != checkpoints[i-2]["stateRef"]
                or set(point["slotKeys"]) != set(checkpoints[i-2]["slotKeys"])):
            return False
    if labels["expectedOutcome"] == "answer" and not set(labels.get("requiredSlots", [])) <= set(checkpoints[-1]["slotKeys"]):
        return False
    return (checkpoints[-1]["route"] == labels["expectedRoute"]
            and checkpoints[-1]["outcome"] == labels["expectedOutcome"])


def _events(obs, size):
    """Sparse but ordered turn indexes; never sort or silently deduplicate."""
    events = {}
    previous = 0
    for event in obs["turns"]:
        if not isinstance(event, dict):
            return None
        i = event.get("turn")
        if type(i) is not int or not previous < i <= size or event.get("parentExecutionId") != obs["executionId"]:
            return None
        events[i] = event
        previous = i
    return events


def _turn(point, event, scope):
    if event is None:
        return "missing-turn"
    status = event.get("status")
    base = {"parentExecutionId", "turn", "status"}
    if status in TERMINAL_FAILURES and set(event) == base:
        return status
    if (status != "completed" or set(event) != base | {"scope", "route", "outcome", "stateRef", "slotKeys"}
            or event["route"] not in ROUTES or event["outcome"] not in OUTCOMES
            or not _slot_keys(event["slotKeys"])
            or not isinstance(event["stateRef"], str) or not REF.fullmatch(event["stateRef"])):
        return "turn-invalid"
    if "asOf" in point:
        event_scope = event["scope"]
        if (not isinstance(event_scope, dict) or set(event_scope) != set(scope)
                or any(key != "asOf" and event_scope.get(key) != scope.get(key) for key in scope)
                or not _same_instant(event_scope.get("asOf"), point["asOf"])):
            return "scope-mismatch"
    elif event["scope"] != scope:
        return "scope-mismatch"
    for key, code in (("route", "route-mismatch"), ("outcome", "outcome-mismatch")):
        if event[key] != point[key]:
            return code
    if set(event["slotKeys"]) != set(point["slotKeys"]):
        return "slot-set-mismatch"
    if event["stateRef"] != point["stateRef"]:
        return "state-mismatch"
    return "turn-agrees"


def compare(dataset, references, observations):
    if not all(isinstance(v, bytes) for v in (dataset, references, observations)):
        raise TypeError("immutable snapshots required")
    reference_hash = hashlib.sha256(references).hexdigest()
    turns, transitions = Counter(), {t: Counter() for t in TRANSITIONS}
    refs, seen = {}, set()
    ref_error = None
    try:
        obj = _decode(references.decode("utf8"))
        if (not isinstance(obj, dict) or set(obj) != {"datasetSha256", "cases"}
                or not isinstance(obj["cases"], list)):
            ref_error = "reference-envelope-invalid"
        elif obj["datasetSha256"] != hashlib.sha256(dataset).hexdigest():
            ref_error = "reference-dataset-mismatch"
        else:
            for case in obj["cases"]:
                if (not isinstance(case, dict) or set(case) != {"id", "turns"} or
                        not isinstance(case["id"], str) or case["id"] in refs):
                    ref_error = "reference-case-invalid"
                    break
                refs[case["id"]] = case["turns"]
    except (ValueError, RecursionError, InvalidOperation):
        ref_error = "reference-envelope-invalid"

    def classify(row, _raw, obs):
        key = row["id"]
        seen.add(key)
        count = sum(turn["role"] == "user" for turn in row["turns"])
        if ref_error or readiness._candidate_gaps(row) or key not in refs:
            turns["reference-incomplete"] += count
            return "reference-incomplete"
        gold = refs[key]
        if not _expected(gold, count, row["labels"], row["scope"]):
            turns["reference-invalid"] += count
            return "reference-invalid"
        events, terminal = {}, None
        if obs is None:
            terminal = "missing-observation"
        elif obs.get("status") in TERMINAL_FAILURES and set(obs) == {"id", "status"}:
            terminal = obs["status"]
        elif (set(obs) != {"id", "status", "executionId", "turns"}
              or obs["status"] not in (*TERMINAL_FAILURES, "partial", "completed")
              or not isinstance(obs["executionId"], str) or not RUN_ID.fullmatch(obs["executionId"])
              or not isinstance(obs["turns"], list)):
            terminal, events = "transcript-invalid", None
        else:
            events = _events(obs, count)
            if events is None:
                terminal = "transcript-invalid"
            elif obs["status"] != "completed":
                terminal = obs["status"]
        agrees = True
        for point in gold:
            code = "transcript-invalid" if events is None else _turn(point, events.get(point["turn"]), row["scope"])
            turns[code] += 1
            transitions[point["transition"]][code] += 1
            agrees &= code == "turn-agrees"
        return terminal or ("all-turns-agree" if agrees else "turn-checks-incomplete")

    result = compare_cases(dataset, observations, "multi-turn", classify, extra_statuses=("partial",),
                           unique_execution_ids=True, snapshot_bindings={"referenceSha256": reference_hash})
    if result["inputValid"] and (ref_error or set(refs) - seen):
        result.update(inputValid=False, gap=ref_error or "reference-case-unselected", caseCounts=None)
        result.pop("expectedOutcomes")
        result.pop("observationStatuses")
    valid = result["inputValid"]
    return dict(result, referenceSha256=reference_hash, expectedUserTurns=sum(turns.values()) if valid else None,
                turnCounts=dict(sorted(turns.items())) if valid else None,
                transitionCounts={k:dict(sorted(v.items())) for k,v in transitions.items()} if valid else None,
                referenceIndependence="unverified", answerCorrectness="unverified")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dataset", type=Path)
    parser.add_argument("--expectations", required=True, type=Path)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    try:
        report = compare(args.dataset.read_bytes(), args.expectations.read_bytes(), sys.stdin.buffer.read())
    except OSError:
        report = dict(inputValid=False, gap="input-read-error", qualityClaim="none", acceptanceReady=False)
    if args.report:
        try:
            with readiness._create_report(args.report) as f:
                json.dump(report, f, indent=2)
                f.write("\n")
        except OSError:
            print(json.dumps(dict(inputValid=False, gap="report-write-error", qualityClaim="none", acceptanceReady=False)))
            return 1
    print(json.dumps(report))
    return 0 if report["inputValid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
