"""Exact SDK citation provenance. All payloads below are synthetic wire data."""
import copy
import json
import unittest

import kb_comparison
from sdk_citations import checked_references


def payload(route=None):
    first = dict(documentId="d1", chunkId="x", version=2,
                 charStart=10, charEnd=16, text="🌏单人标准")
    second = dict(documentId="d2", chunkId="y", version=5,
                  charStart=5, charEnd=9, text="其他条款")
    quote = dict(source="来源2", quote="单人标准", quoteCharStart=12, quoteCharEnd=16)
    claim = dict(id="12345678-1234-4123-8123-123456789abc-c1", text="示例主张", citations=[quote])
    answer = dict(answer="只在合并回答中", claims=[claim], evidence=[second, first])
    if route is None:
        answer.update(modelCalled=True, groundingStatus="claims_model_checked")
    else:
        step = dict(name="knowledge", code="CLAIMS_MODEL_CHECKED", state="COMPLETED")
        answer.update(decision=dict(route=route, httpStatus=200), steps=[step],
                      state="COMPLETED", httpStatus=200, databaseResult=None)
        if route == "MIXED":
            answer["databaseResult"] = "🧮金额 35"
            step["name"] = "explanation"
            claim["citations"].append(dict(source="database", quote="35",
                                           quoteCharStart=5, quoteCharEnd=7))
    return {"evidence": [first, second]}, answer


def project(search, answer, route="KNOWLEDGE"):
    return checked_references(search, answer, route=route)


class SdkCitationsTest(unittest.TestCase):
    def test_direct_and_task_preserve_ranking_version_and_metadata_contract(self):
        for route in (None, "KNOWLEDGE", "MIXED"):
            search, answer = payload(route)
            before = copy.deepcopy((search, answer))
            result = project(search, answer, route or "KNOWLEDGE")
            self.assertEqual((search, answer), before)
            refs = result["references"]
            self.assertEqual(refs["citations"], [dict(documentId="d1", chunkId="x", version="2")])
            self.assertEqual([r["documentId"] for r in refs["retrieved"]], ["d1", "d2"])
            self.assertEqual(result["claimCount"], 1)
            self.assertEqual(result["knowledgeQuoteCount"], 1)
            self.assertEqual(result["databaseQuoteCount"], int(route == "MIXED"))
            self.assertEqual(result["qualityClaim"], "none")
            self.assertEqual(result["claimSupport"], "unverified")
            self.assertFalse(result["acceptanceReady"])
            for text in ("示例主张", "单人标准", "其他条款", "35", "只在合并回答中", "12345678"):
                self.assertNotIn(text, json.dumps(result, ensure_ascii=False))
            if route != "MIXED":
                self.assertEqual(refs, kb_comparison.sdk_references(search, answer))

    def test_wrong_quote_invalid_offsets_and_malformed_source_are_rejected(self):
        for patch in (dict(quote="双人标准"), dict(quoteCharStart=11, quoteCharEnd=15),
                      dict(quoteCharStart=-1), dict(quoteCharEnd=1000), dict(quoteCharStart=True),
                      dict(quoteCharEnd=16.0), dict(quote=""), dict(source="来源1"),
                      dict(quoteCharStart=10, quoteCharEnd=11, quote="\ud83c"),
                      dict(quoteCharStart=11, quoteCharEnd=12, quote="\udf0f"),
                      dict(source="来源02"), dict(source="来源3"), dict(source=["来源2"]),
                      dict(source="database"), dict(raw="not metadata")):
            search, answer = payload()
            answer["claims"][0]["citations"][0].update(patch)
            with self.subTest(patch=patch), self.assertRaisesRegex(ValueError, r"^sdk-[a-z-]+$"):
                project(search, answer)

    def test_correctly_bounded_supplementary_codepoints(self):
        search, answer = payload()
        answer["claims"][0]["citations"][0].update(quote="🌏", quoteCharStart=10, quoteCharEnd=12)
        self.assertEqual(project(search, answer)["knowledgeQuoteCount"], 1)

    def test_invalid_evidence_coordinates_and_unicode_are_rejected(self):
        for patch in (dict(text="💬\ud800人标准"), dict(charStart=True), dict(charEnd=17),
                      dict(charStart=-1), dict(version=False), dict(text=None)):
            search, answer = payload()
            answer["evidence"][1].update(patch)
            with self.subTest(patch=patch), self.assertRaises(ValueError):
                project(search, answer)

    def test_database_source_cannot_use_display_answer_or_non_mixed_route(self):
        search, answer = payload("MIXED")
        with self.assertRaises(ValueError):
            project(search, answer)
        for table in ("", None, "🧮金额 53", "金额 35"):
            answer["answer"] = "🧮金额 35"
            answer["databaseResult"] = table
            with self.subTest(table=table), self.assertRaises(ValueError):
                project(search, answer, "MIXED")
        search, answer = payload("KNOWLEDGE")
        answer["databaseResult"] = "单人标准"
        answer["claims"][0]["citations"][0].update(
            source="database", quoteCharStart=0, quoteCharEnd=4)
        with self.assertRaises(ValueError):
            project(search, answer)

    def test_database_only_citations_cannot_earn_knowledge_hits(self):
        search, answer = payload("MIXED")
        answer["claims"][0]["citations"].pop(0)
        result = project(search, answer, "MIXED")
        self.assertEqual(result["references"]["citations"], [])
        self.assertEqual(result["databaseQuoteCount"], 1)

    def test_multiple_claims_preserve_occurrences_without_turning_table_quotes_into_kb_hits(self):
        search, answer = payload("MIXED")
        second = copy.deepcopy(answer["claims"][0])
        second["id"] = second["id"][:-1] + "2"
        answer["claims"].append(second)
        result = project(search, answer, "MIXED")
        self.assertEqual(result["claimCount"], 2)
        self.assertEqual(result["databaseQuoteCount"], 2)
        self.assertEqual(result["knowledgeQuoteCount"], 2)
        refs = result["references"]["citations"]
        self.assertEqual(refs, [dict(documentId="d1", chunkId="x", version="2")] * 2)
        second["id"] = "a" + second["id"][1:]
        with self.assertRaises(ValueError):
            project(search, answer, "MIXED")

    def test_contradictory_completed_step_is_not_an_audited_answer(self):
        for code in ("NO_EVIDENCE", "EVIDENCE_PROVIDED_UNVERIFIED",
                     "DATABASE_EMPTY", "DATABASE_UNVERIFIED", "CLAIMS_MODEL_CHECKED"):
            search, answer = payload("MIXED")
            answer["steps"].append(dict(state="COMPLETED", code=code))
            with self.subTest(code=code), self.assertRaisesRegex(ValueError, "^sdk-checked-result-required$"):
                project(search, answer, "MIXED")

    def test_missing_or_contradictory_review_cannot_earn_checked_projection(self):
        for patch in (dict(groundingStatus="evidence_provided_unverified"),
                      dict(modelCalled=False), dict(claims=[]), dict(claims=None),
                      dict(decision=None), dict(state="PARTIAL")):
            search, answer = payload()
            with self.subTest(patch=patch), self.assertRaises(ValueError):
                project(search, {**answer, **patch})
        for patch in (dict(state="PARTIAL"), dict(httpStatus=503), dict(steps=[]),
                      dict(decision={"route": "MIXED"}), dict(groundingStatus="claims_model_checked"),
                      dict(steps=[dict(code="CLAIMS_MODEL_CHECKED", state="FAILED")])):
            search, answer = payload("MIXED")
            with self.subTest(patch=patch), self.assertRaises(ValueError):
                project(search, {**answer, **patch}, "MIXED")
        search, answer = payload("MIXED")
        answer["steps"].append(dict(code="INSUFFICIENT_SUPPORT", state="CLARIFY"))
        with self.assertRaises(ValueError):
            project(search, answer, "MIXED")

    def test_claim_identifiers_limits_and_shape(self):
        for text in ("", "x\nx", "\u200d", "[来源1]", "💡" * 4001, "\ud800"):
            search, answer = payload()
            answer["claims"][0]["text"] = text
            with self.assertRaises(ValueError):
                project(search, answer)
        for patch in (dict(id="forged"), dict(citations=[]), dict(citations=[{}] * 9), dict(extra=1)):
            search, answer = payload()
            answer["claims"][0].update(patch)
            with self.assertRaises(ValueError):
                project(search, answer)
        search, answer = payload()
        answer["claims"] *= 2
        with self.assertRaises(ValueError):
            project(search, answer)

    def test_quote_lengths_use_utf16_and_boundaries_preserve_original_content(self):
        for units, valid in ((4000, True), (4001, False)):
            search, answer = payload()
            text = "💡" * units
            answer["evidence"][1].update(text=text, charEnd=10 + units * 2)
            answer["claims"][0]["citations"][0].update(
                quote=text, quoteCharStart=10, quoteCharEnd=10 + units * 2)
            if valid:
                self.assertEqual(project(search, answer)["knowledgeQuoteCount"], 1)
            else:
                with self.assertRaises(ValueError):
                    project(search, answer)

    def test_duplicate_quote_in_same_claim_is_rejected(self):
        search, answer = payload()
        answer["claims"][0]["citations"] *= 2
        with self.assertRaises(ValueError):
            project(search, answer)
