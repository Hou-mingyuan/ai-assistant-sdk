import copy
from hashlib import sha256
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import kb_comparison as kb
from test_readiness import candidate, encoded, fixture


def completed(row):
    gold = row["labels"]["expectedKnowledge"]
    doc = gold["relevantDocumentIds"][0]
    ref = dict(documentId=doc, chunkId=gold["relevantChunkIds"][0],
               version=gold["requiredDocumentVersions"][doc])
    return dict(id=row["id"], status="completed", route="knowledge", outcome="answer",
                scope=row["scope"].copy(), retrieved=[ref.copy()], citations=[ref.copy()])


def envelope(dataset, observations):
    return json.dumps({"datasetSha256": sha256(dataset).hexdigest(), "cases": observations}).encode()


def check(rows, observations):
    dataset = encoded(fixture()+rows)
    return kb.compare(dataset, envelope(dataset, observations))


class KnowledgeComparisonTest(unittest.TestCase):
    def test_sdk_projection_resolves_cited_position_in_answer_not_retrieval(self):
        one = {"documentId":"d1","version":7,"chunkId":"c1","text":"private body"}
        two = {**one,"documentId":"d2","chunkId":"c2"}
        search = {"evidence":[one,two]}
        answer = {"evidence":[two,one],"answer":"private answer","claims":[
            {"text":"private claim","citations":[{"source":"来源1","quote":"private quote"}]}]}
        result = kb.sdk_references(search,answer)
        self.assertEqual([r["documentId"] for r in result["retrieved"]], ["d1","d2"])
        self.assertEqual(result["citations"], [{"documentId":"d2","version":"7","chunkId":"c2"}])
        self.assertNotIn("private",json.dumps(result))

    def test_sdk_projection_refuses_unresolvable_labels_or_missing_structured_claims(self):
        item = {"documentId":"d1","version":1,"chunkId":"c1"}
        for source in ("来源0","来源01","来源2","来源51","database","private text",None):
            with self.assertRaisesRegex(ValueError,"^sdk-source-unresolved$"):
                kb.sdk_references({"evidence":[item]}, {"evidence":[item],
                                  "claims":[{"citations":[{"source":source}]}]})
        with self.assertRaisesRegex(ValueError,"^sdk-structured-citations-unavailable$"):
            kb.sdk_references({"evidence":[item]}, {"evidence":[item],"answer":"[来源1]"})
        with self.assertRaisesRegex(ValueError,"^sdk-evidence-invalid$"):
            kb.sdk_references({"evidence":[{**item,"version":True}]},{"evidence":[],"claims":[]})

    def test_complete_sets_repeated_references_and_sanitized_output(self):
        row = candidate("kb")
        actual = completed(row)
        actual["retrieved"] *= 3
        actual["citations"] *= 2
        report = check([row], [actual])
        self.assertEqual(report["caseCounts"], {"reference-coverage-complete": 1})
        self.assertTrue(all(n == 1 for n in report["answerReferenceCoverage"].values()))
        self.assertEqual(report["qualityClaim"], "none")
        self.assertFalse(report["acceptanceReady"])
        for text in (row["id"], *actual["citations"][0].values(), row["scope"]["fixturePrincipal"]):
            self.assertNotIn(text, json.dumps(report))

    def test_top_twenty_ranks_are_not_deduplicated_or_reordered(self):
        row = candidate("kb")
        actual = completed(row)
        other = dict(documentId="other", chunkId="other", version="v")
        actual["retrieved"] = [other]*20 + actual["retrieved"]
        report = check([row], [actual])
        self.assertEqual(report["caseCounts"], {"retrieval-coverage-incomplete": 1})
        self.assertEqual(report["answerReferenceCoverage"]["retrievedDocumentsAt20"], 0)
        self.assertEqual(report["answerReferenceCoverage"]["citedChunks"], 1)
        actual["retrieved"].pop(0)
        self.assertEqual(check([row],[actual])["caseCounts"], {"reference-coverage-complete": 1})

    def test_wrong_doc_or_version_cannot_credit_a_chunk(self):
        row = candidate("kb")
        for change in (dict(documentId="other-doc"), dict(version="stale")):
            actual = completed(row)
            actual["retrieved"][0].update(change)
            report = check([row],[actual])
            self.assertEqual(report["answerReferenceCoverage"]["retrievedChunksAt20"], 0)
            self.assertEqual(report["caseCounts"], {"retrieval-coverage-incomplete": 1})

    def test_multiple_documents_keep_per_document_version_and_separate_hit_counts(self):
        row = candidate("kb")
        actual = completed(row)
        g = row["labels"]["expectedKnowledge"]
        g["relevantDocumentIds"].append("second-doc")
        g["relevantChunkIds"].append("second-chunk")
        g["requiredDocumentVersions"]["second-doc"] = "r2"
        second = dict(documentId="second-doc", chunkId="second-chunk", version="r2")
        actual["retrieved"].append({**second, "chunkId":"sibling"})
        actual["citations"].append(second)
        report = check([row], [actual])
        counts = report["answerReferenceCoverage"]
        self.assertEqual((counts["retrievedDocumentsAt20"], counts["retrievedChunksAt20"]), (2, 1))
        self.assertEqual((counts["citedDocuments"], counts["citedChunks"]), (2, 2))
        self.assertEqual(report["claimSupport"], "unverified")
        self.assertEqual(report["chunkDocumentMembership"], "unverified")

    def test_expanded_citation_and_stale_or_unlabeled_citation_are_distinct(self):
        row = candidate("kb")
        actual = completed(row)
        actual["citations"] = []
        self.assertEqual(check([row],[actual])["caseCounts"], {"citation-coverage-incomplete": 1})
        actual = completed(row)
        extra = actual["citations"][0].copy()
        actual["citations"].append(extra)
        extra["version"] = "stale"
        self.assertEqual(check([row],[actual])["caseCounts"], {"citation-version-mismatch": 1})
        extra.update(documentId="other-doc")
        self.assertEqual(check([row],[actual])["caseCounts"], {"additional-citation-unlabeled": 1})

    def test_scope_route_outcome_and_payload_shape_cannot_inflate_coverage(self):
        row = candidate("kb")
        for field, value, code in (
            ("scope", {**row["scope"], "authorizationVersion":"v-stale"}, "scope-mismatch"),
            ("route", "chat", "route-mismatch"),
            ("retrieved", [{"private-value":"no echo"}], "observation-invalid"),
            ("citations", None, "observation-invalid"), ("rawContent","no echo","observation-invalid"),
        ):
            actual = completed(row)
            actual[field] = value
            report = check([row],[actual])
            self.assertEqual(report["caseCounts"], {code:1})
            self.assertNotIn("no echo", json.dumps(report))
            self.assertEqual(report["answerReferenceCoverage"]["citedChunks"], 0)
            self.assertEqual(report["answerReferenceCoverage"]["expectedChunks"], 1)

    def test_wrong_answer_outcome_does_not_erase_observed_authorized_retrieval(self):
        row = candidate("kb")
        actual = completed(row)
        actual.update(outcome="refusal", citations=[])
        report = check([row], [actual])
        self.assertEqual(report["caseCounts"], {"outcome-mismatch": 1})
        self.assertEqual(report["answerReferenceCoverage"]["retrievedChunksAt20"], 1)
        self.assertEqual(report["answerReferenceCoverage"]["citedChunks"], 0)

    def test_unexecuted_and_failed_answer_cases_keep_their_reference_denominator(self):
        rows = [candidate("kb", i) for i in range(6)] + [candidate("db"),candidate("mixed")]
        obs = [completed(rows[0])] + [dict(id=r["id"],status=s)
                  for r,s in zip(rows[1:], kb.TERMINAL_FAILURES)]
        report = check(rows,obs)
        self.assertEqual(report["eligibleCases"], 6)
        self.assertEqual(report["caseCounts"], dict.fromkeys(
            ("reference-coverage-complete","missing-observation",*kb.TERMINAL_FAILURES), 1))
        self.assertEqual(report["answerReferenceCoverage"]["expectedDocuments"], 6)
        self.assertEqual(report["answerReferenceCoverage"]["retrievedDocumentsAt20"], 1)

    def test_insufficient_evidence_is_not_an_answer_coverage_case(self):
        row = candidate("kb", outcome="insufficient-evidence")
        actual = completed(row)
        del actual["retrieved"], actual["citations"]
        actual["outcome"] = "insufficient-evidence"
        g=row["labels"]["expectedKnowledge"]
        g.update(relevantDocumentIds=[],relevantChunkIds=[],requiredClaims=[],requiredDocumentVersions={})
        self.assertEqual(check([row],[actual])["caseCounts"], {"reference-inconsistent":1})
        g["evidenceInsufficient"]=True
        report=check([row],[actual])
        self.assertEqual(report["caseCounts"], {"negative-outcome-agrees":1})
        self.assertEqual(report["answerReferenceCoverage"]["answerCases"], 0)

    def test_incomplete_reference_is_visible_in_cohort_but_not_retrieval_denominator(self):
        row=candidate("kb")
        actual=completed(row)
        row["labels"]["expectedKnowledge"]["requiredDocumentVersions"]={}
        report=check([row],[actual])
        self.assertEqual(report["eligibleCases"],1)
        self.assertEqual(report["caseCounts"], {"reference-incomplete":1})
        self.assertEqual(report["answerReferenceCoverage"]["expectedDocuments"],0)

    def test_whole_dataset_and_snapshot_alignment_block_partial_aggregates(self):
        row=candidate("kb")
        actual=completed(row)
        duplicate=copy.deepcopy(row)
        duplicate["split"]="dev"
        self.assertEqual(check([row,duplicate],[actual])["gap"], "dataset-invalid")
        for obs in ([actual,actual],[dict(id="EX-KB-001",status="failed")]):
            r=check([row],obs)
            self.assertEqual(r["gap"], "observation-id-conflict")
            self.assertIsNone(r["answerReferenceCoverage"])
        data=encoded(fixture()+[row])
        self.assertEqual(kb.compare(data+b"\n",envelope(data,[actual]))["gap"],"dataset-binding-mismatch")

    def test_blank_crlf_and_unicode_separators_preserve_physical_record_numbers(self):
        row = candidate("kb")
        row["turns"][0]["text"] += "\u2028line separator within a JSON string"
        records = fixture() + [row]
        data = b"\r\n" + b"\r\n\r\n".join(
            json.dumps(r, ensure_ascii=False).encode("utf8") for r in records)
        report = kb.compare(data, envelope(data, [completed(row)]))
        self.assertEqual(report["eligibleCases"], 1)
        self.assertEqual(report["caseCounts"], {"reference-coverage-complete": 1})

    def test_cli_uses_stdin_and_preserves_existing_report(self):
        with tempfile.TemporaryDirectory(prefix="b64-kb-test-") as directory:
            src=Path(directory)/"synthetic.jsonl"
            out=Path(directory)/"aggregate.json"
            row=candidate("kb")
            data=encoded(fixture()+[row])
            src.write_bytes(data)
            payload=envelope(data,[completed(row)])
            cmd=[sys.executable,"-B",kb.__file__,str(src),"--report",str(out)]
            first=subprocess.run(cmd,input=payload,capture_output=True,check=True)
            stored=out.read_bytes()
            self.assertEqual(json.loads(first.stdout),json.loads(stored))
            self.assertEqual(json.loads(stored)["observationsSha256"],sha256(payload).hexdigest())
            self.assertNotEqual(subprocess.run(cmd,input=payload,capture_output=True).returncode,0)
            self.assertEqual(out.read_bytes(),stored)
