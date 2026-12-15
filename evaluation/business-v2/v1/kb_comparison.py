"""Compare ranked and cited KB reference metadata in memory; report counts only."""

import re

from comparison_common import OUTCOMES, ROUTES, TERMINAL_FAILURES, compare_cases, run_cli
import readiness


REF_FIELDS = {"documentId", "chunkId", "version"}
BASE_FIELDS = {"id", "status", "route", "outcome", "scope"}
SOURCE = re.compile(r"来源([1-9]|[1-4][0-9]|50)")


def sdk_references(search_result, answer_result):
    """Project structured SDK SearchResult/AnswerResult objects without answer or quote text."""
    def evidence(item):
        if (not isinstance(item, dict) or type(item.get("version")) is not int
                or item["version"] < 1 or not all(isinstance(item.get(k), str) and item[k].strip()
                                                  for k in ("documentId", "chunkId"))):
            raise ValueError("sdk-evidence-invalid")
        return {"documentId": item["documentId"], "chunkId": item["chunkId"], "version": str(item["version"])}

    if not isinstance(search_result, dict) or not isinstance(search_result.get("evidence"), list):
        raise ValueError("sdk-ranking-unavailable")
    if not isinstance(answer_result, dict) or not isinstance(answer_result.get("evidence"), list):
        raise ValueError("sdk-answer-evidence-unavailable")
    if not isinstance(answer_result.get("claims"), list):
        raise ValueError("sdk-structured-citations-unavailable")
    ranked = [evidence(item) for item in search_result["evidence"]]
    selected = [evidence(item) for item in answer_result["evidence"]]
    cited = []
    for claim in answer_result["claims"]:
        if not isinstance(claim, dict) or not isinstance(claim.get("citations"), list):
            raise ValueError("sdk-citations-invalid")
        for citation in claim["citations"]:
            source = citation.get("source") if isinstance(citation, dict) else None
            label = SOURCE.fullmatch(source) if isinstance(source, str) else None
            if label is None or int(label[1]) > len(selected):
                raise ValueError("sdk-source-unresolved")
            cited.append(selected[int(label[1]) - 1].copy())
    return {"retrieved": ranked, "citations": cited}


def _references(value):
    return isinstance(value, list) and all(
        isinstance(ref, dict) and set(ref) == REF_FIELDS
        and all(isinstance(v, str) and v.strip() for v in ref.values())
        for ref in value
    )


def _hits(references, versions, documents, chunks):
    matched_docs, matched_chunks = set(), set()
    for ref in references:
        doc = ref["documentId"]
        if doc in documents and versions.get(doc) == ref["version"]:
            matched_docs.add(doc)
            if ref["chunkId"] in chunks:
                matched_chunks.add(ref["chunkId"])
    return len(matched_docs), len(matched_chunks)


def compare_reference_case(row, obs, coverage):
    labels = row["labels"]
    gold = labels.get("expectedKnowledge", {})
    if readiness._candidate_gaps(row):
        return "reference-incomplete"
    outcome = labels["expectedOutcome"]
    if outcome == "insufficient-evidence" and not gold.get("evidenceInsufficient"):
        return "reference-inconsistent"
    documents = set(gold.get("relevantDocumentIds", []))
    chunks = set(gold.get("relevantChunkIds", []))
    versions = gold.get("requiredDocumentVersions", {})
    if outcome == "answer":
        # Count before inspecting the observation: missing and failed answers
        # contribute zero hits but keep their reference denominator.
        coverage["answerCases"] += 1
        coverage["expectedDocuments"] += len(documents)
        coverage["expectedChunks"] += len(chunks)
    if obs is None:
        return "missing-observation"
    status = obs.get("status")
    if status in TERMINAL_FAILURES and set(obs) == {"id", "status"}:
        return status
    if (status != "completed" or not BASE_FIELDS <= obs.keys()
            or obs.keys() - BASE_FIELDS - {"retrieved", "citations"}
            or not isinstance(obs["scope"], dict)
            or obs["route"] not in ROUTES or obs["outcome"] not in OUTCOMES):
        return "observation-invalid"
    if obs["scope"] != row["scope"]:
        return "scope-mismatch"
    if obs["route"] != labels["expectedRoute"]:
        return "route-mismatch"
    if obs["outcome"] == "answer" and not {"retrieved", "citations"} <= obs.keys():
        return "observation-invalid"
    retrieved, citations = obs.get("retrieved", []), obs.get("citations", [])
    if not _references(retrieved) or not _references(citations):
        return "observation-invalid"
    stale = any(ref["documentId"] in documents and versions[ref["documentId"]] != ref["version"]
                for ref in citations)
    if outcome != "answer":
        if obs["outcome"] != outcome:
            return "outcome-mismatch"
        if stale:
            return "citation-version-mismatch"
        return "negative-outcome-agrees"
    # Rank positions include duplicates. Repeated hits only count once.
    top = _hits(retrieved[:20], versions, documents, chunks)
    cited = _hits(citations, versions, documents, chunks)
    coverage["retrievedDocumentsAt20"] += top[0]
    coverage["retrievedChunksAt20"] += top[1]
    coverage["citedDocuments"] += cited[0]
    coverage["citedChunks"] += cited[1]
    if obs["outcome"] != outcome:
        return "outcome-mismatch"
    if stale:
        return "citation-version-mismatch"
    expected = len(documents), len(chunks)
    if top != expected:
        return "retrieval-coverage-incomplete"
    if cited != expected:
        return "citation-coverage-incomplete"
    if any(r["documentId"] not in documents or r["chunkId"] not in chunks for r in citations):
        return "additional-citation-unlabeled"
    return "reference-coverage-complete"


def compare(dataset, observations):
    coverage = dict(answerCases=0, expectedDocuments=0, expectedChunks=0,
                    retrievedDocumentsAt20=0, retrievedChunksAt20=0,
                    citedDocuments=0, citedChunks=0)

    def classify(row, _raw_line, obs):
        return compare_reference_case(row, obs, coverage)

    report = compare_cases(dataset, observations, "kb", classify)
    report["answerReferenceCoverage"] = coverage if report["inputValid"] else None
    report["claimSupport"] = "unverified"
    report["chunkDocumentMembership"] = "unverified"
    return report


if __name__ == "__main__":
    raise SystemExit(run_cli(compare, __doc__))
