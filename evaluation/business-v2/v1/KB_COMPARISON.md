# Offline knowledge evidence comparison

Use `kb_comparison.compare(dataset_bytes, observation_bytes)` for an in-memory
diagnostic. The CLI takes an approved scenario file, reads observations from
standard input, and optionally creates a new aggregate report:

```text
python -B evaluation/business-v2/v1/kb_comparison.py <scenario-file> --report <new-report.json>
```

Supply a UTF-8 JSON envelope with `datasetSha256` (digest of the exact scenario
bytes) and `cases`. The evaluator validates the **whole** scenario dataset
before selecting pure KB holdout cases with an eligible source declaration under readiness.py.
Each observed case must have a unique eligible ID. Missing cases remain in the
denominator. A duplicate or unselected ID or a different input digest prevents
publication of partial counts. DB and KB share this selection and binding code.

| Status | Observation fields |
| --- | --- |
| `failed`, `timeout`, `cancelled`, `unsupported` | `id`, `status` |
| `completed` | `id`, `status`, actual `scope`, `route`, and `outcome` |
| Completed with outcome `answer` | Also supply `retrieved` and `citations` arrays. For other outcomes these arrays may be omitted. |

Each reference contains only `documentId`, `chunkId` and `version`, all nonblank
strings. Build both lists from the same execution in approved memory. Preserve
the original search order and capture the retrieval limit in the external run
manifest. The first 20 returned positions are examined; repeated rows consume
positions but cannot earn a second hit. Final citations may refer to context
added after retrieval.

`sdk_references(search_result, answer_result)` projects a serialized SDK
`SearchResult` and a structured `AnswerResult` into those two lists. It resolves
each claim citation's one-based `来源N` against the answer's selected evidence.
It preserves the SDK storage revision as a decimal string. If the reference
labels use a different version namespace, establish a mapping against the
approved snapshot before comparing. Never substitute a version from the gold
labels. Missing structured claims or unresolvable labels raise fixed codes.
An integration that lacks a usable observation must retain that case in the
run denominator. Do not write the original SDK payload or quotes to disk.

### Check exact quotes before projecting references

The metadata adapter above only checks reference identity. Use the separate
strict adapter when the run captures structured, reviewed SDK citations.

```python
from sdk_citations import checked_references

audit = checked_references(search_result, answer_result, route="KNOWLEDGE")
observation.update(audit["references"])
```

Supply the actual ranking and result from one execution. The caller must bind
the execution and trusted scope independently. The adapter accepts a direct
`claims_model_checked` answer with `modelCalled=true` or a completed
`KNOWLEDGE` or `MIXED` task with a successful `CLAIMS_MODEL_CHECKED` step.
For a task, use the observed route and check it against the returned decision.
See [mixed observations](MIXED_COMPARISON.md) for table citations.

Each `来源N` refers to the Nth item of the selected evidence. The strict
projection checks the passage length and exact quote at the absolute UTF-16
offsets, including supplementary characters. It checks server claim IDs,
claim and quote limits, and repeated citations within a claim. A malformed,
unreviewed or partial result raises `ValueError` with a fixed code before
any counts are returned. Retain failures in the denominator and preserve the
observed terminal status. Do not retry failures with the metadata-only adapter.

Only `references` belongs in the KB observation. Keep `claimCount`,
`knowledgeQuoteCount` and `databaseQuoteCount` separate from retrieval and
coverage counts. The check compares against the supplied SDK payload. It
cannot attest a frozen source, permissions, semantic support or independent
business approval. Run the synthetic controls with
`python -B -m unittest discover -s evaluation/business-v2/v1 -p test_sdk_citations.py`.

`eligibleCases`, `expectedOutcomes`, `observationStatuses`, and `caseCounts`
describe the full selected cohort. `answerReferenceCoverage` counts distinct
reference documents and chunks per locally valid expected answer, summed over
the cohort. Unobserved and failed answers contribute their reference counts
and zero hits. A completed in-scope KB retrieval can earn retrieval hits even
if its final outcome was a refusal. Stale revisions cannot earn hits. Case
codes classify incomplete retrieval, missing citations, stale citations and
extra unlabeled citations. Empty cohorts produce counts, never percentages.
Exit 0 means the aggregate was produced; inspect the case counts.

Business-v2 supplies separate sets of relevant document IDs and chunk IDs.
They cannot establish which chunk belongs to which document when several are
labeled. Membership, applicability of the actual frozen policy, support for
required claims, forbidden claims, and refusal wording still require separate
evidence. An additional unlabeled citation may be valid. A covered reference
set does not certify the answer. The report always has `qualityClaim=none`,
`claimSupport=unverified`, and `acceptanceReady=false`.
