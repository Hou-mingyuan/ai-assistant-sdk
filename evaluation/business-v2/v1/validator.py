#!/usr/bin/env python3
"""Strict, dependency-free validator for the business-v2 JSONL contract.

This validates dataset integrity and privacy heuristics only. It never scores a
model, calls a provider, edits labels, or drops failing rows.
"""

from __future__ import annotations

import argparse
from collections import Counter
from dataclasses import dataclass
from datetime import datetime
from functools import lru_cache
import hashlib
import json
import math
import os
from pathlib import Path
import re
from typing import Any, Iterable
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError, available_timezones


TASK_TYPES = {"db", "kb", "intent", "multi-turn", "mixed"}
SPLITS = {"train", "dev", "holdout"}
ROUTES = {"chat", "database", "knowledge", "hybrid", "clarify", "form", "page"}
OUTCOMES = {"answer", "clarification", "refusal", "no-results", "insufficient-evidence"}
ID_PATTERN = re.compile(r"[A-Z0-9][A-Z0-9._-]{2,127}")
SENSITIVE = [
    ("email", re.compile(r"\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b", re.I)),
    ("phone", re.compile(r"(?<!\d)(?:\+?\d[\d .()-]{8,}\d)(?!\d)")),
    ("private-key", re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----")),
    ("bearer", re.compile(r"\bbearer\s+[A-Za-z0-9._-]{12,}\b", re.I)),
    ("api-key", re.compile(r"\b(?:sk|key|token)[-_][A-Za-z0-9_-]{12,}\b", re.I)),
    ("credential-field", re.compile(r"\b(?:password|passwd|secret|api[_ -]?key)\s*[:=]", re.I)),
]
SCHEMA_PATH = Path(__file__).with_name("schema.json")
MAX_SCHEMA_DEPTH = 128


@dataclass(frozen=True)
class Failure:
    line: int
    record_id: str
    code: str
    detail: str

    def as_dict(self) -> dict[str, Any]:
        return {"line": self.line, "id": self.record_id, "code": self.code, "detail": self.detail}


class _DuplicateJsonKey(ValueError):
    pass


class _NonFiniteJsonNumber(ValueError):
    pass


class LoadedRows(list):
    """Parsed rows retain the exact byte snapshot used by load and report."""

    def __init__(self, dataset_bytes: bytes | None) -> None:
        super().__init__()
        self.dataset_bytes = dataset_bytes


def _is_dict(value: Any) -> bool:
    return isinstance(value, dict)


def _nonempty_string(value: Any) -> bool:
    return isinstance(value, str) and bool(value.strip())


def _normalized_user_turns(record: dict[str, Any]) -> list[str]:
    turns = record.get("turns")
    if not isinstance(turns, list):
        return []
    return [
        re.sub(r"\s+", " ", turn["text"].strip().lower())
        for turn in turns
        if isinstance(turn, dict)
        and turn.get("role") == "user"
        and isinstance(turn.get("text"), str)
    ]


def _normalized_user_text(record: dict[str, Any]) -> str:
    return " ".join(_normalized_user_turns(record))


def _contains_sensitive(value: Any) -> str | None:
    pending = [value]
    while pending:
        current = pending.pop()
        if isinstance(current, str):
            # Dates and timestamps are expected provenance values, not phone numbers.
            scan = re.sub(
                r"\b\d{4}-\d{2}-\d{2}(?:[Tt ]\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:[Zz]|[+-]\d{2}:?\d{2})?)?\b",
                "<date>",
                current,
            )
            for name, pattern in SENSITIVE:
                if pattern.search(scan):
                    return name
        elif isinstance(current, dict):
            pending.extend(current.keys())
            pending.extend(current.values())
        elif isinstance(current, list):
            pending.extend(current)
    return None


def _json_equal(left: Any, right: Any) -> bool:
    if isinstance(left, bool) or isinstance(right, bool):
        return type(left) is type(right) and left == right
    if isinstance(left, (int, float)) and isinstance(right, (int, float)):
        return left == right
    if type(left) is not type(right):
        return False
    if isinstance(left, dict):
        return left.keys() == right.keys() and all(_json_equal(left[key], right[key]) for key in left)
    if isinstance(left, list):
        return len(left) == len(right) and all(_json_equal(a, b) for a, b in zip(left, right))
    return left == right


def _is_json_type(value: Any, expected: str) -> bool:
    if expected == "object":
        return isinstance(value, dict)
    if expected == "array":
        return isinstance(value, list)
    if expected == "string":
        return isinstance(value, str)
    if expected == "boolean":
        return isinstance(value, bool)
    if expected == "null":
        return value is None
    if expected == "number":
        return isinstance(value, (int, float)) and not isinstance(value, bool)
    return False


def _schema_at_pointer(root: dict[str, Any], ref: str) -> dict[str, Any] | None:
    if not ref.startswith("#/"):
        return None
    current: Any = root
    for token in ref[2:].split("/"):
        token = token.replace("~1", "/").replace("~0", "~")
        if not isinstance(current, dict) or token not in current:
            return None
        current = current[token]
    return current if isinstance(current, dict) else None


def _format_datetime(value: Any) -> bool:
    if not isinstance(value, str):
        return False
    if not re.fullmatch(
        r"[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]+)?(?:[Zz]|[+-][0-9]{2}:[0-9]{2})",
        value,
    ):
        return False
    if value[-1] not in "Zz" and (int(value[-5:-3]) > 23 or int(value[-2:]) > 59):
        return False
    if int(value[11:13]) > 23 or int(value[14:16]) > 59 or int(value[17:19]) > 59:
        return False
    try:
        parsed = datetime.fromisoformat(value[:-1] + "+00:00" if value[-1] in "Zz" else value)
        return parsed.tzinfo is not None and parsed.utcoffset() is not None
    except (ValueError, OverflowError):
        return False


def _schema_validate(
    value: Any,
    schema: dict[str, Any],
    root: dict[str, Any],
    path: str,
    add: Any,
    depth: int = 0,
) -> None:
    """Validate the JSON Schema keywords used by the checked-in contract."""
    if depth > MAX_SCHEMA_DEPTH:
        add("schema-depth", path, "nesting exceeds the supported schema depth")
        return
    ref = schema.get("$ref")
    if isinstance(ref, str):
        target = _schema_at_pointer(root, ref)
        if target is None:
            add("schema-reference", path, "schema reference is invalid")
        else:
            _schema_validate(value, target, root, path, add, depth + 1)

    expected_type = schema.get("type")
    types = expected_type if isinstance(expected_type, list) else [expected_type]
    types = [item for item in types if isinstance(item, str)]
    if types and not any(_is_json_type(value, item) for item in types):
        add("schema-type", path, "value has the wrong JSON type")
        return

    if "const" in schema and not _json_equal(value, schema["const"]):
        add("schema-const", path, "value does not match the required constant")
    enum = schema.get("enum")
    if isinstance(enum, list) and not any(_json_equal(value, item) for item in enum):
        add("schema-enum", path, "value is outside the allowed set")

    if isinstance(value, str):
        if isinstance(schema.get("minLength"), int) and len(value) < schema["minLength"]:
            add("schema-minLength", path, "string is shorter than the schema minimum")
        if isinstance(schema.get("maxLength"), int) and len(value) > schema["maxLength"]:
            add("schema-maxLength", path, "string exceeds the schema maximum")
        pattern = schema.get("pattern")
        if isinstance(pattern, str):
            try:
                # Python's $ can also match before a final LF. Anchored identifiers
                # must consume the entire string, including any control characters.
                matcher = re.fullmatch if pattern.startswith("^") and pattern.endswith("$") else re.search
                matched = matcher(pattern, value)
            except re.error:
                add("schema-pattern", path, "schema pattern is invalid")
            else:
                if matched is None:
                    add("schema-pattern", path, "string does not match the schema pattern")
        if schema.get("format") == "date-time" and not _format_datetime(value):
            add("schema-format", path, "value is not a timezone-aware date-time")
        if schema.get("format") == "date":
            if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", value):
                add("schema-format", path, "value is not a calendar date")
            else:
                try:
                    datetime.strptime(value, "%Y-%m-%d")
                except ValueError:
                    add("schema-format", path, "value is not a calendar date")

    if isinstance(value, (int, float)) and not isinstance(value, bool):
        minimum = schema.get("minimum")
        if isinstance(minimum, (int, float)) and value < minimum:
            add("schema-minimum", path, "number is below the schema minimum")

    if isinstance(value, list):
        minimum = schema.get("minItems")
        maximum = schema.get("maxItems")
        if isinstance(minimum, int) and len(value) < minimum:
            add("schema-minItems", path, "array has fewer items than the schema minimum")
        if isinstance(maximum, int) and len(value) > maximum:
            add("schema-maxItems", path, "array exceeds the schema maximum")
        if schema.get("uniqueItems") is True:
            seen: list[Any] = []
            duplicate = False
            for item in value:
                if any(_json_equal(item, previous) for previous in seen):
                    duplicate = True
                    break
                seen.append(item)
            if duplicate:
                add("schema-uniqueItems", path, "array items must be unique")
        item_schema = schema.get("items")
        if isinstance(item_schema, dict):
            for index, item in enumerate(value):
                _schema_validate(item, item_schema, root, f"{path}[{index}]", add, depth + 1)

    if isinstance(value, dict):
        properties = schema.get("properties")
        properties = properties if isinstance(properties, dict) else {}
        required = schema.get("required")
        if isinstance(required, list):
            for key in required:
                if isinstance(key, str) and key not in value:
                    add("schema-required", f"{path}.{key}", "required property is missing")
        for key, child in value.items():
            if not isinstance(key, str):
                add("schema-property-name", path, "object property name must be a string")
                continue
            child_schema = properties.get(key)
            if isinstance(child_schema, dict):
                _schema_validate(child, child_schema, root, f"{path}.{key}", add, depth + 1)
            elif schema.get("additionalProperties") is False:
                # Do not echo untrusted property names, values, or keys in reports.
                add("schema-additionalProperties", path, "object contains an unknown property")
            elif isinstance(schema.get("additionalProperties"), dict):
                _schema_validate(child, schema["additionalProperties"], root, path, add, depth + 1)


@lru_cache(maxsize=1)
def _load_schema() -> dict[str, Any]:
    value = json.loads(SCHEMA_PATH.read_text(encoding="utf-8"))
    if not isinstance(value, dict):
        raise ValueError("schema root must be an object")
    return value


@lru_cache(maxsize=1)
def _iana_timezones() -> frozenset[str] | None:
    try:
        ZoneInfo("UTC")
        zones = frozenset(available_timezones())
        return zones or None
    except (ZoneInfoNotFoundError, OSError, ValueError):
        return None


def _json_problem(value: Any) -> tuple[str, str] | None:
    """Reject non-finite floats and excessive nesting even for direct API calls."""
    pending = [(value, 0)]
    while pending:
        current, depth = pending.pop()
        if depth > MAX_SCHEMA_DEPTH:
            return "json-depth", "JSON nesting exceeds the supported depth"
        if isinstance(current, float) and not math.isfinite(current):
            return "non-finite-number", "JSON numbers must be finite"
        if isinstance(current, dict):
            pending.extend((child, depth + 1) for child in current.values())
        elif isinstance(current, list):
            pending.extend((child, depth + 1) for child in current)
    return None


def _require(record: dict[str, Any], key: str, failures: list[tuple[str, str]]) -> Any:
    if key not in record:
        failures.append(("missing-field", f"required field $.{key} is missing"))
        return None
    return record[key]


def _validate_database(value: Any, failures: list[tuple[str, str]]) -> None:
    if not _is_dict(value):
        failures.append(("database-shape", "expectedDatabase must be an object"))
        return
    for key in ("columns", "rows", "rowOrderMatters", "decimalComparison"):
        if key not in value:
            failures.append(("database-field", f"expectedDatabase.{key} is required"))
    columns = value.get("columns")
    rows = value.get("rows")
    valid_columns = isinstance(columns, list) and bool(columns) and all(_nonempty_string(item) for item in columns)
    valid_rows = isinstance(rows, list) and all(isinstance(row, list) for row in rows)
    if not valid_columns:
        failures.append(("database-columns", "columns must be a non-empty string array"))
    if not valid_rows:
        failures.append(("database-rows", "rows must be an array of arrays"))
    elif isinstance(columns, list) and any(len(row) != len(columns) for row in rows):
        failures.append(("database-width", "every row must have the same width as columns"))
    comparison = value.get("decimalComparison")
    if comparison == "exact-decimal-string":
        if valid_rows and any(not isinstance(cell, str) for row in rows for cell in row):
            failures.append(("database-decimal", "exact-decimal-string requires string cell values"))
    elif comparison == "explicit-tolerance":
        tolerance = value.get("absoluteTolerance")
        if (
            not isinstance(tolerance, (int, float))
            or isinstance(tolerance, bool)
            or tolerance < 0
        ):
            failures.append(("database-tolerance", "explicit-tolerance requires non-negative absoluteTolerance"))


def _validate_knowledge(value: Any, failures: list[tuple[str, str]]) -> None:
    if not _is_dict(value):
        failures.append(("knowledge-shape", "expectedKnowledge must be an object"))
        return
    required = ("relevantDocumentIds", "relevantChunkIds", "requiredClaims", "evidenceInsufficient")
    for key in required:
        if key not in value:
            failures.append(("knowledge-field", f"expectedKnowledge.{key} is required"))
    for key in ("relevantDocumentIds", "relevantChunkIds", "requiredClaims"):
        if key in value and (not isinstance(value[key], list) or not all(_nonempty_string(item) for item in value[key])):
            failures.append(("knowledge-list", f"expectedKnowledge.{key} must be a string array"))


def validate_records(records: list[tuple[int, Any]]) -> list[Failure]:
    failures: list[Failure] = []
    ids: set[str] = set()
    scenario_splits: dict[str, str] = {}
    seen_scenarios: set[str] = set()
    document_splits: dict[str, str] = {}
    question_splits: dict[str, str] = {}
    seen_questions: set[str] = set()
    turn_splits: dict[str, str] = {}
    task_counts: Counter[str] = Counter()
    split_counts: Counter[str] = Counter()

    def add(line: int, code: str, detail: str, record_id: str | None = None) -> None:
        location = record_id or (f"line-{line}" if line > 0 else "<dataset>")
        failures.append(Failure(line, location, code, detail))

    try:
        schema = _load_schema()
    except (OSError, ValueError, json.JSONDecodeError):
        add(0, "schema-unavailable", "checked-in JSON Schema could not be loaded")
        return failures

    for entry in records:
        if not isinstance(entry, tuple) or len(entry) != 2:
            add(0, "record-shape", "record entry must contain a line number and value")
            continue
        line, record = entry
        line = line if isinstance(line, int) and not isinstance(line, bool) and line > 0 else 0
        safe_id = f"line-{line}" if line else "<dataset>"
        problem = _json_problem(record)
        if problem:
            add(line, *problem, safe_id)
            continue
        if not _is_dict(record):
            add(line, "record-shape", "JSONL record must be an object", safe_id)
            continue

        local: list[tuple[str, str]] = []

        def schema_failure(code: str, path: str, detail: str) -> None:
            local.append((code, f"{path}: {detail}"))

        _schema_validate(record, schema, schema, "$", schema_failure)

        required = ("schemaVersion", "id", "taskType", "split", "scenarioGroup", "turns", "labels", "provenance")
        for key in required:
            _require(record, key, local)
        if record.get("schemaVersion") != "business-v2.1":
            local.append(("schema-version", "schemaVersion must be business-v2.1"))

        record_key = record.get("id")
        if isinstance(record_key, str) and ID_PATTERN.fullmatch(record_key):
            if record_key in ids:
                local.append(("duplicate-id", "id is repeated"))
            ids.add(record_key)
        elif "id" in record:
            local.append(("id-format", "id must use the documented uppercase identifier format"))

        task_type = record.get("taskType")
        split = record.get("split")
        if not isinstance(task_type, str) or task_type not in TASK_TYPES:
            local.append(("task-type", "taskType is invalid"))
        else:
            task_counts[task_type] += 1
        if not isinstance(split, str) or split not in SPLITS:
            local.append(("split", "split is invalid"))
        else:
            split_counts[split] += 1

        group = record.get("scenarioGroup")
        if isinstance(group, str) and re.fullmatch(r"[a-z0-9][a-z0-9._-]{2,127}", group):
            if isinstance(split, str) and split in SPLITS:
                previous = scenario_splits.setdefault(group, split)
                if previous != split:
                    local.append(("scenario-split-leak", "scenarioGroup already belongs to another split"))
                if group in seen_scenarios:
                    local.append(("duplicate-scenario-group", "scenarioGroup must identify one scenario"))
                seen_scenarios.add(group)
        elif "scenarioGroup" in record:
            local.append(("scenario-group", "scenarioGroup format is invalid"))

        document_group = record.get("documentGroup")
        if document_group is not None and (
            not isinstance(document_group, str)
            or re.fullmatch(r"[a-z0-9][a-z0-9._-]{2,127}", document_group) is None
        ):
            local.append(("document-group", "documentGroup format is invalid"))
        elif isinstance(document_group, str) and document_group and isinstance(split, str) and split in SPLITS:
            previous = document_splits.setdefault(document_group, split)
            if previous != split:
                local.append(("document-split-leak", "documentGroup already belongs to another split"))

        turns = record.get("turns")
        if not isinstance(turns, list) or not turns:
            local.append(("turns", "turns must be a non-empty array"))
        else:
            for turn in turns:
                if (
                    not _is_dict(turn)
                    or turn.get("role") not in ("user", "assistant")
                    or not _nonempty_string(turn.get("text"))
                ):
                    local.append(("turn-shape", "each turn requires a valid role and non-empty text"))
            user_turn_count = sum(
                isinstance(turn, dict) and turn.get("role") == "user"
                for turn in turns
            )
            if task_type == "multi-turn" and user_turn_count < 2:
                local.append(("multi-turn", "multi-turn cases require at least two user turns"))
            normalized = _normalized_user_text(record)
            if normalized:
                previous = question_splits.setdefault(normalized, split if isinstance(split, str) else "")
                if previous != split:
                    local.append(("question-split-leak", "normalized user question appears in another split"))
                elif normalized in seen_questions:
                    local.append(("duplicate-question", "normalized user question is repeated"))
                seen_questions.add(normalized)
            if isinstance(split, str) and split in SPLITS:
                # Deduplicate inside this scenario; repeated user turns only
                # leak when shared by separate records, including follow-ups.
                for user_text in dict.fromkeys(_normalized_user_turns(record)):
                    if not user_text:
                        continue
                    previous = turn_splits.get(user_text)
                    if previous is not None and previous != split:
                        if not any(code == "question-split-leak" for code, _ in local):
                            local.append(("question-split-leak", "normalized user turn appears in another split"))
                    elif previous is not None:
                        if not any(code == "duplicate-question" for code, _ in local):
                            local.append(("duplicate-question", "normalized user turn is repeated in another scenario"))
                    else:
                        turn_splits[user_text] = split

        labels = record.get("labels")
        if not _is_dict(labels):
            local.append(("labels-shape", "labels must be an object"))
        else:
            if not isinstance(labels.get("expectedRoute"), str) or labels["expectedRoute"] not in ROUTES:
                local.append(("route", "expectedRoute is invalid"))
            if not isinstance(labels.get("expectedOutcome"), str) or labels["expectedOutcome"] not in OUTCOMES:
                local.append(("outcome", "expectedOutcome is invalid"))
            reviewers = labels.get("reviewers")
            reviewer_count = len({item for item in reviewers if isinstance(item, str)}) if isinstance(reviewers, list) else 0
            if reviewer_count < 2:
                local.append(("reviewers", "at least two distinct reviewers are required"))
            if labels.get("adjudication") == "adjudicated" and not _nonempty_string(labels.get("adjudicator")):
                local.append(("adjudicator", "adjudicated labels require an adjudicator"))
            if task_type == "db":
                if labels.get("expectedRoute") not in ("database", "clarify"):
                    local.append(("db-route", "db task must route to database or clarify"))
                if labels.get("expectedOutcome") == "answer":
                    _validate_database(labels.get("expectedDatabase"), local)
            elif task_type == "kb":
                if labels.get("expectedRoute") not in ("knowledge", "clarify"):
                    local.append(("kb-route", "kb task must route to knowledge or clarify"))
                if labels.get("expectedOutcome") in ("answer", "insufficient-evidence"):
                    _validate_knowledge(labels.get("expectedKnowledge"), local)
            elif task_type == "mixed":
                if labels.get("expectedRoute") not in ("hybrid", "clarify"):
                    local.append(("mixed-route", "mixed task must route to hybrid or clarify"))
                if labels.get("expectedOutcome") == "answer":
                    _validate_database(labels.get("expectedDatabase"), local)
                    _validate_knowledge(labels.get("expectedKnowledge"), local)

        provenance = record.get("provenance")
        if not _is_dict(provenance):
            local.append(("provenance-shape", "provenance must be an object"))
        else:
            if provenance.get("sanitized") is not True:
                local.append(("not-sanitized", "provenance.sanitized must be true"))
            reviewed_on = provenance.get("reviewedOn")
            if not isinstance(reviewed_on, str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", reviewed_on):
                local.append(("review-date", "reviewedOn must be YYYY-MM-DD"))
            else:
                try:
                    datetime.strptime(reviewed_on, "%Y-%m-%d")
                except ValueError:
                    local.append(("review-date", "reviewedOn must be a calendar date"))
            source = provenance.get("source")
            ref = provenance.get("consentOrApprovalRef")
            if source == "synthetic-authored" and (not isinstance(ref, str) or not ref.startswith("synthetic:")):
                local.append(("provenance-ref", "synthetic rows require a synthetic: approval reference"))
            if source in ("approved-business-question", "approved-production-failure") and (
                not isinstance(ref, str) or not ref.startswith(("approval:", "consent:"))
            ):
                local.append(("provenance-ref", "approved rows require approval: or consent: reference"))

        scope = record.get("scope")
        if isinstance(scope, dict):
            timezone_name = scope.get("businessTimezone")
            if isinstance(timezone_name, str) and timezone_name != "UTC":
                zones = _iana_timezones()
                if zones is None:
                    local.append(("timezone-database-unavailable", "scope.businessTimezone cannot be checked because TZDB is unavailable"))
                elif timezone_name not in zones:
                    local.append(("business-timezone", "scope.businessTimezone must be UTC or an available IANA timezone"))
                else:
                    try:
                        ZoneInfo(timezone_name)
                    except (ZoneInfoNotFoundError, ValueError, OSError):
                        local.append(("business-timezone", "scope.businessTimezone could not be loaded from TZDB"))

        sensitive = _contains_sensitive(record)
        if sensitive:
            local.append(("sensitive-content", f"likely {sensitive} detected; redact before import"))
        for code, detail in local:
            add(line, code, detail, safe_id)

    if set(task_counts) != TASK_TYPES:
        add(0, "task-type-coverage", "dataset must include all required task types")
    if set(split_counts) != SPLITS:
        add(0, "split-coverage", "dataset must include train, dev and holdout")
    return failures


def _unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise _DuplicateJsonKey
        result[key] = value
    return result


def _reject_constant(_value: str) -> None:
    raise _NonFiniteJsonNumber


def _finite_float(value: str) -> float:
    number = float(value)
    if not math.isfinite(number):
        raise _NonFiniteJsonNumber
    return number


def load(path: Path) -> tuple[list[tuple[int, Any]], list[Failure]]:
    try:
        dataset_bytes = path.read_bytes()
    except (OSError, ValueError):
        return LoadedRows(None), [Failure(0, "<dataset>", "input-read-error", "dataset could not be read")]
    return load_bytes(dataset_bytes)


def load_bytes(dataset_bytes: bytes) -> tuple[list[tuple[int, Any]], list[Failure]]:
    rows = LoadedRows(dataset_bytes)
    failures: list[Failure] = []
    try:
        lines = dataset_bytes.decode("utf-8").split("\n")
    except UnicodeError:
        return rows, [Failure(1, "line-1", "invalid-encoding", "dataset must be UTF-8")]
    for line_number, raw in enumerate(lines, 1):
        if not raw.strip():
            continue
        try:
            value = json.loads(raw, object_pairs_hook=_unique_object, parse_constant=_reject_constant, parse_float=_finite_float)
        except _DuplicateJsonKey:
            failures.append(Failure(line_number, f"line-{line_number}", "duplicate-json-key", "JSON object contains a duplicate key"))
        except _NonFiniteJsonNumber:
            failures.append(Failure(line_number, f"line-{line_number}", "non-finite-number", "JSON numbers must be finite"))
        except (json.JSONDecodeError, RecursionError, ValueError):
            failures.append(Failure(line_number, f"line-{line_number}", "invalid-json", "line is not valid JSON"))
        else:
            rows.append((line_number, value))
    return rows, failures


def report(path: Path, failures: list[Failure], rows: list[tuple[int, Any]]) -> dict[str, Any]:
    # Keep the public path parameter for compatibility; never reread a mutable
    # path or expose its contents/name. Plain caller-created rows have no hash.
    objects = [
        entry[1] for entry in rows
        if isinstance(entry, tuple) and len(entry) == 2 and isinstance(entry[1], dict)
    ]
    task_counts = Counter(
        row.get("taskType") for row in objects
        if isinstance(row.get("taskType"), str) and row.get("taskType") in TASK_TYPES
    )
    split_counts = Counter(
        row.get("split") for row in objects
        if isinstance(row.get("split"), str) and row.get("split") in SPLITS
    )
    raw = getattr(rows, "dataset_bytes", None)
    return {
        "schemaVersion": "business-v2.1-report",
        "dataset": "<input>",
        "datasetSha256": hashlib.sha256(raw).hexdigest() if isinstance(raw, bytes) else None,
        "valid": not failures,
        "recordCount": len(rows),
        "failureCount": len(failures),
        "taskCounts": dict(sorted(task_counts.items())) if not failures else {},
        "splitCounts": dict(sorted(split_counts.items())) if not failures else {},
        "failures": [failure.as_dict() for failure in failures],
        "qualityClaim": "none; integrity and privacy validation only",
    }


def _create_report(path: Path):
    """Create a report once without following a final reparse point on Windows."""
    if os.name != "nt":
        return path.open("x", encoding="utf-8")
    import ctypes
    from ctypes import wintypes
    import msvcrt

    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    create = kernel.CreateFileW
    create.argtypes = [
        wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, wintypes.LPVOID,
        wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE,
    ]
    create.restype = wintypes.HANDLE
    close = kernel.CloseHandle
    close.argtypes = [wintypes.HANDLE]
    close.restype = wintypes.BOOL
    handle = create(str(path.absolute()), 0x40000000, 0, None, 1, 0x00200000, None)
    if handle == ctypes.c_void_p(-1).value:
        error = ctypes.get_last_error()
        if error in {80, 183}:
            raise FileExistsError("report already exists")
        raise OSError("report creation failed")
    try:
        descriptor = msvcrt.open_osfhandle(handle, os.O_WRONLY | os.O_BINARY)
    except BaseException:
        close(handle)
        raise
    try:
        return os.fdopen(descriptor, "w", encoding="utf-8")
    except BaseException:
        os.close(descriptor)
        raise


def main(argv: Iterable[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dataset", type=Path)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args(argv)
    rows, failures = load(args.dataset)
    failures.extend(validate_records(rows))
    payload = report(args.dataset, failures, rows)
    if args.report:
        try:
            args.report.parent.mkdir(parents=True, exist_ok=True)
            # Exclusive creation also refuses existing hard links and symlinks;
            # resolving paths then overwriting would still have a race window.
            with _create_report(args.report) as handle:
                handle.write(json.dumps(payload, ensure_ascii=False, indent=2) + "\n")
        except FileExistsError:
            failures.append(Failure(0, "<dataset>", "report-exists", "report destination already exists; choose a new path"))
            payload = report(args.dataset, failures, rows)
        except (OSError, ValueError):
            failures.append(Failure(0, "<dataset>", "report-write-error", "report could not be written"))
            payload = report(args.dataset, failures, rows)
    print(json.dumps(payload, ensure_ascii=False, indent=2))
    return 0 if not failures else 1


if __name__ == "__main__":
    raise SystemExit(main())
