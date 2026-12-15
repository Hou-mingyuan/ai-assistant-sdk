# Independent business evaluation contract, v2.1

This directory defines a validator for a future independently reviewed business
evaluation set. It is a data quality gate, not an accuracy benchmark result and
does not call the model, database, knowledge store, or external providers.

Each JSONL row is one scenario. `taskType` must be one of `db`, `kb`, `intent`,
`multi-turn`, or `mixed`. Every row must explicitly declare `train`, `dev`, or
`holdout`. A scenario group belongs to exactly one split. A document group also
belongs to exactly one split, so the same policy/document family cannot leak from
development into holdout. The validator rejects duplicate IDs, duplicate
scenario groups, duplicate normalized user turns, cross-split document groups,
and holdout rows without at least two distinct reviewers.
Each normalized user turn is checked across records, so a shared first question
with different follow-ups still counts as leakage across splits or duplication
within a split. Repeated turns inside one scenario are allowed. The earlier
whole-conversation duplicate check is also retained.

Labels require two reviewers and either agreement or explicit adjudication. The
`provenance` block requires sanitized content, a review date, an approval or
consent reference (or an explicit synthetic reference), and an authoring revision.
The validator rejects likely secrets, credentials, private keys, bearer tokens,
email addresses, and phone numbers. These checks are conservative heuristics;
they do not identify every production identifier or replace human privacy review.
Both object keys and values are scanned, including dynamic document-version keys.

The checked-in `schema.json` is the structural source of truth. The validator
implements its local references, object properties (including rejection of
unknown fields), required fields, constants, enums, JSON types, patterns, item
counts, string lengths, numeric minimums, uniqueness, and date-time format. It
also preserves the business checks: split isolation, duplicate scenarios and
questions, task-specific routes and labels, at least two user turns for a
multi-turn case, adjudicator requirements, approval-reference consistency,
calendar review dates, nonempty database columns, row widths, exact string cells,
and an explicit nonnegative tolerance when requested. Optional database and
knowledge label blocks must satisfy the schema even on other task types.

Duplicate JSON object keys (including escaped spellings of the same key),
`NaN`, `Infinity`, and floats that overflow to infinity are rejected. Invalid
record shapes and nested field types produce failures instead of tracebacks.
JSON nesting beyond 128 levels is rejected as a resource bound. Integer size is
also subject to Python's standard JSON decoder limit. This is an implementation
of this contract's keywords, not a general-purpose JSON Schema engine.

When `scope` is present, all five fields are required. `asOf` must be a valid
calendar date-time with seconds and an explicit `Z` or numeric offset, for
example `2026-12-08T00:00:00Z` or `2026-12-08T08:00:00+08:00`. Lowercase `t`/`z`
are accepted; naive dates, out-of-range offsets, and `24:00:00` are rejected.
Leap-second timestamps are not supported by Python's datetime representation.

`businessTimezone` accepts `UTC` without an external timezone database. Other
values must be names from an available IANA TZDB and load successfully through
Python's `zoneinfo`. If the TZDB is missing or unreadable, an IANA-zone row fails
with `timezone-database-unavailable`; it is not silently accepted and is not
reported as an invalid zone. With an available TZDB, unknown zone names fail with
`business-timezone`. Windows Python may have no system TZDB. Operators can supply
a trusted TZif directory through `PYTHONTZPATH`, or install the optional `tzdata`
package in their Python environment. The validator itself performs no installation
or download and does not connect to PostgreSQL or other services.

Run the standard-library validator from the repository root:

```powershell
python -B evaluation/business-v2/v1/validator.py evaluation/business-v2/v1/examples.jsonl
python -B -m unittest discover -s evaluation/business-v2/v1 -p 'test_*.py'
```

The examples use `Asia/Shanghai`. Install an IANA timezone database or set `PYTHONTZPATH` to a trusted TZif directory when the local Python installation lacks it. Tests include missing-timezone-data cases.

The report preserves every failure and exits nonzero when the dataset is invalid.
It reports counts by task type and split only after all rows pass. It does not
compute quality scores, alter labels, silently drop failures, or claim production
accuracy. A real holdout must be locked, independently reviewed, and replaced
when any of its rows are used for tuning.

Failure identifiers are `line-N` and fixed schema paths. Input IDs, unknown keys,
dynamic document-version keys, values, filenames and parser exception messages
are never echoed into reports. `dataset` is the fixed marker `<input>`; the
SHA-256 and line numbers link a report to its original dataset without including
its contents. The CLI reads input bytes once and computes the hash from that
same validation snapshot, even if the file later changes. Programmatic callers
should pass the rows returned by `load`/`load_bytes` to `report`; a plain list of
rows has no byte provenance and reports a null SHA-256. Read failures also report
a null hash, while invalid UTF-8 retains the hash of the bytes actually read.

`--report` exclusively creates a new file. An existing destination (including
the input itself or an existing hard/symbolic link) returns `report-exists` and
is preserved. Choose a new report filename on each run. UTF-8/read errors and
report-write errors are structured failures.
Keep the source dataset and report together in approved storage for review.

The included `examples.jsonl` is a tiny structural fixture with one row per task
type. It is intentionally synthetic and cannot support an accuracy claim.

## Offline business evaluation readiness

`readiness.py` adds a separate declaration gate without changing the v2.1 schema,
validator or five examples. It validates **all** input rows, including train, dev
and synthetic rows, before computing any candidate counts. A parse, privacy,
schema or leakage failure makes `counts` null; invalid rows are never silently
excluded to make the holdout pass.

Only holdout rows whose source is `approved-business-question` or
`approved-production-failure` count as declared candidates. These source names
and their approval/consent references are local declarations, not verified
approvals. Requirements are at least 1,000 candidates, including 300 with
`taskType=db` and 300 with `taskType=kb`. Mixed and multi-turn cases are counted
separately and cannot fill pure DB/KB quotas, regardless of their route or label
blocks. Synthetic examples never contribute to these quotas.

Every candidate must declare the complete scope (tenant, principal, authorization
version, business timezone and timezone-aware time anchor). The schema permits
absent scope for input integrity; this additional gate reports `scope-missing`.
Candidate counts remain visible when additional metadata is missing, and the
missing metadata blocks `localReady` instead of silently reducing the cohort.

For an `answer`, task type **or** expected route determines whether database and
knowledge expectations are needed. This includes database/knowledge/hybrid
routes on intent and multi-turn cases. Every supplied database expectation needs
a nonblank `businessDefinitionVersion` and the existing database row/decimal
checks. A knowledge answer needs nonempty documents, chunks and required claims,
with `evidenceInsufficient=false`. Every referenced document needs its own
nonblank `requiredDocumentVersions` entry and a `documentGroup` for split
isolation. An unrelated version-map entry does not cover a referenced document.
The checker verifies declarations, not whether a chunk belongs to a document or
a version matches the actual approved snapshot; that requires external review.

Clarification, refusal, no-results and insufficient-evidence outcomes do not need
invented result blocks or documents. The schema's existing requirements still apply
(for example, a KB insufficient-evidence case needs its knowledge block, whose
evidence lists may be empty). If a negative case actually supplies a database
expectation or references documents, those declared expectations/references
still require the applicable business/document versions. Chunks without any
referenced document are a separate gap.

```powershell
python -B evaluation/business-v2/v1/readiness.py evaluation/business-v2/v1/examples.jsonl
python -B -m unittest discover -s evaluation/business-v2/v1 -p 'test_readiness.py'
python -B -m unittest discover -s evaluation/business-v2/v1 -p 'test_validator.py'
```

The same TZDB requirements described above apply. The checked-in examples pass
input validation with a TZDB, but readiness correctly exits 1 with zero approved
holdout candidates. The checker performs no provider/database calls and writes
no input questions, rows, knowledge contents or audio. Unit tests construct
test-only approval declarations in memory; they are not real business evidence.

The `check_bytes` API accepts immutable bytes only. The CLI reads the input once;
validation, candidate counts and `datasetSha256` use precisely those bytes.
Only fixed codes, counts, booleans and that hash appear in the report; input IDs,
scope values, document names/versions, approval references and paths are omitted.
`holdout-*-shortfall` counts are the missing number of scenarios; other local
metadata gap counts are affected scenarios, at most once per code per scenario.
Validation code counts preserve all detected failures, including excluded splits.
Read errors have a null hash. Report output is exclusively created: POSIX uses
`x`; Windows uses native `CREATE_NEW` with `FILE_FLAG_OPEN_REPARSE_POINT` because
the Windows CRT can follow dangling links even with `x`. Existing files, input
aliases, hard links and symbolic links (including dangling links) are preserved.
Write failures produce fixed `report-exists` or `report-write-error` codes.

Exit 0 means only `localReady=true`. The external requirements always remain
`unverified`: source approval, reviewer independence, holdout freeze, DB/KB
snapshots, scope/business rules, provider/model/price/network/load conditions,
actual business execution, real-user acceptance, and staged rollout/rollback.
`acceptanceReady` remains false and `qualityClaim` is exactly `none`, even when
all local declarations pass. No accuracy, latency, cost or independent-review
result is inferred from local declarations or synthetic tests.
