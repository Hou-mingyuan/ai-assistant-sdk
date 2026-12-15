#!/usr/bin/env python3
"""Offline declaration readiness, never business quality or external approval.

The only evaluation API accepts immutable bytes: parsing, full-input validation,
candidate counts and the reported SHA-256 all describe that same snapshot.
"""

from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
from typing import Any, Iterable

import validator


APPROVED_SOURCES = frozenset({"approved-business-question", "approved-production-failure"})
MINIMUMS = {"total": 1000, "db": 300, "kb": 300}
EXTERNAL_REQUIREMENTS = (
    "external-source-approval-unverified",
    "external-reviewer-independence-unverified",
    "external-holdout-freeze-unverified",
    "external-data-snapshots-unverified",
    "external-scope-business-rules-unverified",
    "external-provider-conditions-unverified",
    "external-business-execution-unverified",
    "external-real-user-acceptance-unverified",
    "external-rollout-rollback-unverified",
)


def _nonblank(value: Any) -> bool:
    return isinstance(value, str) and bool(value.strip())


def _candidate_gaps(row: dict[str, Any]) -> set[str]:
    """Called only after the complete input passes the unchanged B42 validator."""
    gaps: set[str] = set()
    if "scope" not in row:
        gaps.add("scope-missing")

    labels = row["labels"]
    task = row["taskType"]
    route = labels["expectedRoute"]
    answer = labels["expectedOutcome"] == "answer"
    database = labels.get("expectedDatabase")
    knowledge = labels.get("expectedKnowledge")
    needs_database = answer and (task in {"db", "mixed"} or route in {"database", "hybrid"})
    needs_knowledge = answer and (task in {"kb", "mixed"} or route in {"knowledge", "hybrid"})

    # No invented result block is required for clarification, refusal, empty
    # results or insufficient evidence. An explicitly supplied DB expectation
    # still needs its business definition, including an empty result expectation.
    if needs_database and database is None:
        gaps.add("database-expectation-missing")
    if database is not None:
        database_failures: list[tuple[str, str]] = []
        validator._validate_database(database, database_failures)
        if database_failures:
            gaps.add("database-expectation-invalid")
        if not _nonblank(database.get("businessDefinitionVersion")):
            gaps.add("database-business-version-missing")

    if needs_knowledge and knowledge is None:
        gaps.add("knowledge-expectation-missing")
    if knowledge is not None:
        knowledge_failures: list[tuple[str, str]] = []
        validator._validate_knowledge(knowledge, knowledge_failures)
        if knowledge_failures:
            gaps.add("knowledge-expectation-invalid")
        documents = knowledge["relevantDocumentIds"]
        chunks = knowledge["relevantChunkIds"]
        if needs_knowledge:
            if knowledge["evidenceInsufficient"]:
                gaps.add("knowledge-answer-evidence-insufficient")
            if not documents or any(not _nonblank(value) for value in documents):
                gaps.add("knowledge-answer-documents-missing")
            if not chunks or any(not _nonblank(value) for value in chunks):
                gaps.add("knowledge-answer-chunks-missing")
            if not knowledge["requiredClaims"] or any(
                not _nonblank(value) for value in knowledge["requiredClaims"]
            ):
                gaps.add("knowledge-answer-claims-missing")
        # Pin every actual reference even on negative outcomes. Empty negative
        # evidence needs no invented document/version. Unrelated map entries
        # cannot satisfy a referenced document's version requirement.
        versions = knowledge.get("requiredDocumentVersions", {})
        if any(not _nonblank(versions.get(document)) for document in documents):
            gaps.add("knowledge-document-version-missing")
        if documents and "documentGroup" not in row:
            gaps.add("knowledge-document-group-missing")
        if chunks and not documents:
            gaps.add("knowledge-chunks-without-documents")
    return gaps


def _report(
    snapshot: bytes | None,
    rows: list[tuple[int, Any]],
    failures: list[validator.Failure],
) -> dict[str, Any]:
    gaps: Counter[str] = Counter()
    counts = None
    if failures:
        gaps["input-invalid"] = 1
    else:
        # Do not filter before validation: train/dev/synthetic records can leak
        # user turns, scenario groups or document groups into the holdout.
        holdout = [row for _, row in rows if row["split"] == "holdout"]
        candidates = [row for row in holdout if row["provenance"]["source"] in APPROVED_SOURCES]
        by_task = Counter(row["taskType"] for row in candidates)
        counts = {
            "allRecords": len(rows),
            "holdoutRecords": len(holdout),
            "excludedSyntheticHoldout": len(holdout) - len(candidates),
            "approvedSourceHoldout": len(candidates),
            "approvedHoldoutByTask": {task: by_task[task] for task in sorted(validator.TASK_TYPES)},
        }
        for key, observed in (("total", len(candidates)), ("db", by_task["db"]), ("kb", by_task["kb"])):
            if observed < MINIMUMS[key]:
                gaps[f"holdout-{key}-shortfall"] = MINIMUMS[key] - observed
        for row in candidates:
            gaps.update(_candidate_gaps(row))

    return {
        "schemaVersion": "business-v2.1-readiness-report",
        "dataset": "<input>",
        "datasetSha256": hashlib.sha256(snapshot).hexdigest() if snapshot is not None else None,
        "inputValid": not failures,
        "validation": {
            "recordCount": len(rows),
            "failureCount": len(failures),
            "failureCodeCounts": dict(sorted(Counter(failure.code for failure in failures).items())),
        },
        "minimums": dict(MINIMUMS),
        "counts": counts,
        "gaps": [{"code": code, "count": count} for code, count in sorted(gaps.items())],
        "localReady": not gaps,
        "externalRequirements": [{"code": code, "status": "unverified"} for code in EXTERNAL_REQUIREMENTS],
        "acceptanceReady": False,
        "qualityClaim": "none",
    }


def check_bytes(snapshot: bytes) -> dict[str, Any]:
    """Evaluate one immutable input snapshot without network or dataset file I/O.

    Caller-created/mutable rows are deliberately not accepted as byte provenance.
    Local declarations never verify the external requirements in the report.
    The existing validator reads its checked-in schema and applicable local TZDB.
    """
    if not isinstance(snapshot, bytes):
        raise TypeError("readiness input must be immutable bytes")
    rows, failures = validator.load_bytes(snapshot)
    failures.extend(validator.validate_records(rows))
    return _report(snapshot, rows, failures)


def _output_failure(payload: dict[str, Any], code: str) -> None:
    payload["gaps"].append({"code": code, "count": 1})
    payload["gaps"].sort(key=lambda gap: gap["code"])
    payload["localReady"] = False


def _create_report(path: Path):
    """Atomically create a new final component, refusing even dangling links.

    Windows CRT open('x') can follow a dangling symbolic link and create its
    target. CREATE_NEW with OPEN_REPARSE_POINT refuses the link itself. No
    exists-then-open check is used, so a racing existing final path also fails.
    """
    if os.name != "nt":
        return path.open("x", encoding="utf-8")
    import ctypes
    from ctypes import wintypes
    import msvcrt

    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    create = kernel.CreateFileW
    create.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD,
                       wintypes.LPVOID, wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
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
    try:
        snapshot = args.dataset.read_bytes()
    except (OSError, ValueError):
        payload = _report(None, [], [validator.Failure(0, "<dataset>", "input-read-error", "input unreadable")])
    else:
        payload = check_bytes(snapshot)
    if args.report:
        try:
            args.report.parent.mkdir(parents=True, exist_ok=True)
            with _create_report(args.report) as handle:
                handle.write(json.dumps(payload, ensure_ascii=False, indent=2) + "\n")
        except FileExistsError:
            _output_failure(payload, "report-exists")
        except (OSError, ValueError):
            _output_failure(payload, "report-write-error")
    print(json.dumps(payload, ensure_ascii=False, indent=2))
    return 0 if payload["localReady"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
