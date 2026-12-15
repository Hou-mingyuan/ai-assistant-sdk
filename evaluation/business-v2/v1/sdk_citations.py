"""Project checked Java SDK citations in memory without retaining raw text.

This is a stricter, opt-in companion to the existing reference coverage adapter.
An exact match to a returned passage cannot establish semantic claim support.
"""

import re
import unicodedata

from kb_comparison import SOURCE, sdk_references


CLAIM_ID = re.compile(r"([a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12})-c([1-9]|[12][0-9]|3[0-2])")
CITATION_FIELDS = {"source", "quote", "quoteCharStart", "quoteCharEnd"}
INCOMPATIBLE_STEPS = (
    "INSUFFICIENT_SUPPORT", "KNOWLEDGE_POLICY_CONFLICT", "KNOWLEDGE_DATE_CLARIFICATION",
    "AUDIENCE_CLARIFICATION", "NO_EVIDENCE", "EVIDENCE_PROVIDED_UNVERIFIED",
    "DATABASE_EMPTY", "DATABASE_UNVERIFIED", "DATABASE_CLARIFICATION",
    "DATABASE_DEPENDENCY_UNRESOLVED",
)


def _require(condition, code):
    if not condition:
        raise ValueError(code)


def _units(value, code, *, bounded=False):
    _require(isinstance(value, str) and value.strip(), code)
    if bounded:
        _require(len(value) <= 8000, code)
    try:
        data = value.encode("utf-16-le")
    except UnicodeEncodeError:
        raise ValueError(code) from None
    if bounded:
        _require(len(data) <= 16000, code)
    return data


def _offsets(start, end, code):
    _require(type(start) is int and type(end) is int and 0 <= start < end <= 2**31 - 1, code)


def _checked_table(result, route):
    """Reject partial, unreviewed and contradictory observations before counting any quotes."""
    code = "sdk-checked-result-required"
    _require(route in ("KNOWLEDGE", "MIXED") and isinstance(result, dict), code)
    if "groundingStatus" in result:
        _require(route == "KNOWLEDGE" and result["groundingStatus"] == "claims_model_checked"
                 and result.get("modelCalled") is True
                 and not {"decision", "steps", "state", "databaseResult"} & result.keys(), code)
        return None

    decision = result.get("decision")
    steps = result.get("steps")
    _require(isinstance(decision, dict) and decision.get("route") == route
             and decision.get("httpStatus") == 200 and result.get("httpStatus") == 200
             and result.get("state") == "COMPLETED" and isinstance(steps, list)
             and all(isinstance(step, dict) and step.get("state") == "COMPLETED"
                     and isinstance(step.get("code"), str) and step["code"] not in INCOMPATIBLE_STEPS
                     for step in steps)
             and sum(step.get("code") == "CLAIMS_MODEL_CHECKED" for step in steps) == 1, code)
    table = result.get("databaseResult")
    if route == "MIXED":
        return _units(table, "sdk-database-unavailable")
    _require(table is None, code)
    return None


def _passage(item):
    code = "sdk-evidence-invalid"
    _require(isinstance(item, dict), code)
    start, end = item.get("charStart"), item.get("charEnd")
    _offsets(start, end, code)
    text = _units(item.get("text"), code)
    _require(end - start == len(text) // 2, code)
    return start, text


def _verify(citation, passages, table):
    code = "sdk-citation-invalid"
    _require(isinstance(citation, dict) and set(citation) == CITATION_FIELDS, code)
    source = citation["source"]
    _require(isinstance(source, str), code)
    if source == "database":
        _require(table is not None, "sdk-source-unresolved")
        offset, text = 0, table
    else:
        label = SOURCE.fullmatch(source)
        _require(label and int(label[1]) <= len(passages), "sdk-source-unresolved")
        offset, text = passages[int(label[1]) - 1]

    start, end = citation["quoteCharStart"], citation["quoteCharEnd"]
    _offsets(start, end, code)
    quote = _units(citation["quote"], code, bounded=True)
    # A strict UTF-16 encoder cannot produce a leading low or trailing high surrogate.
    # Exact bytes plus in-range endpoints therefore reject both split-pair boundaries.
    left, right = 2 * (start - offset), 2 * (end - offset)
    _require(0 <= left < right <= len(text) and text[left:right] == quote, "sdk-quote-mismatch")


def checked_references(search_result, result, *, route):
    """Validate a checked AnswerResult or TaskResult and project only KB references.

    Pass the observed route (KNOWLEDGE or MIXED) and the same execution's ranking.
    Only the returned 'references' belongs in a KB observation. Database quotes
    have their own count and confer no knowledge hits or DB comparison success.
    """
    table = _checked_table(result, route)
    evidence, claims = result.get("evidence"), result.get("claims")
    _require(isinstance(evidence, list) and 1 <= len(evidence) <= 50, "sdk-evidence-invalid")
    _require(isinstance(claims, list) and 1 <= len(claims) <= 32, "sdk-claims-invalid")
    passages = [_passage(item) for item in evidence]
    citations = []
    database_count = 0
    prefix = None
    for ordinal, claim in enumerate(claims, 1):
        code = "sdk-claim-invalid"
        _require(isinstance(claim, dict) and set(claim) == {"id", "text", "citations"}
                 and isinstance(claim["id"], str), code)
        match = CLAIM_ID.fullmatch(claim["id"])
        _require(match and int(match[2]) == ordinal and (prefix is None or prefix == match[1]), code)
        prefix = match[1]
        text = claim["text"]
        _units(text, code, bounded=True)
        _require(not any(unicodedata.category(c) in ("Cc", "Cf", "Zl", "Zp") for c in text)
                 and not re.search(r"\[\s*(?:来源|数据表)", text), code)
        refs = claim["citations"]
        _require(isinstance(refs, list) and 1 <= len(refs) <= 8, code)
        seen = set()
        for citation in refs:
            _verify(citation, passages, table)
            key = citation["source"], citation["quote"]
            _require(key not in seen, "sdk-citation-duplicate")
            seen.add(key)
            if citation["source"] == "database":
                database_count += 1
            else:
                citations.append({"source": citation["source"]})

    # Delegate version and rank projection to the existing metadata adapter.
    references = sdk_references(search_result, {"evidence": evidence, "claims": [{"citations": citations}]})
    return dict(references=references, claimCount=len(claims), knowledgeQuoteCount=len(citations),
                databaseQuoteCount=database_count, claimSupport="unverified", qualityClaim="none",
                acceptanceReady=False)
