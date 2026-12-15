# Compare context across turns

`multiturn_comparison.compare(dataset, references, observations)` takes three
immutable byte snapshots. The CLI takes the approved scenario file and a separate
sanitized reference file, receives observations on stdin, and writes aggregate
counts only:

```text
python -B evaluation/business-v2/v1/multiturn_comparison.py scenarios.jsonl --expectations reviewed.json --report new-report.json
```

The scenario schema labels the final outcome. It cannot establish the intended
state after earlier turns. Have the reference owner freeze the intermediate
expectations before execution. Do not derive them from the observed response.
Use scenarios whose user turns share the declared tenant, principal, authorization
version and business timezone. Project a changing business filter or date into
slots. A legitimate change in the admission clock can be represented by an
optional per-checkpoint `asOf` anchor. A changing principal, tenant, ACL or
authorization version remains outside this comparator's coverage.

The reference envelope has `datasetSha256` and `cases`. Each case has an eligible
multi-turn scenario `id` and an ordered `turns` list. Include one checkpoint
for **each user turn**. Assistant messages do not increment the 1-based index.
A checkpoint has `turn`, `transition` (start/retain/refine/reset), `route`,
`outcome`, `slotKeys` and `stateRef`. Only the first checkpoint may be a start.
A retain checkpoint must keep the preceding tracked slot set and values. The
last checkpoint must agree with the scenario's expected route and outcome.
For an answer it must cover every named required slot.

For a scenario crossing an admission-time boundary, every checkpoint may also
carry an aware ISO-8601 `asOf`. Once one checkpoint declares it, every
checkpoint must declare it. The first anchor must equal the dataset scope's
`asOf`, later anchors must be monotonic, and equivalent UTC offsets compare as
the same instant. Fractional seconds are compared without truncation up to the
comparator's 100-digit input bound. During
such a comparison the observed scope must retain exactly the dataset's tenant,
principal, authorization version and business timezone, and its `asOf` must
match that checkpoint. A checkpoint with no `asOf` keeps the legacy exact-scope
comparison, so a changing clock cannot be silently accepted.

Use `project_slots(canonical_values, key)` inside the approved environment to
create `slotKeys` and a keyed SHA-256 `stateRef`. Supply the same privately held
key (at least 32 bytes) for the reference and capture paths. Canonicalize names,
units, version IDs, dates and values using the same approved business rules.
Use a dictionary of slot names and string values. An absent key, an empty
value and a changed value are distinct. Capture **effective** runtime state
from the caller's authorized instrumentation, independent of the reference.
Leave a turn missing if that state cannot be observed. Do not persist the
key, raw state, user messages or raw planner/DB/KB contents.

The observation envelope requires `datasetSha256`, the exact `referenceSha256`
and `cases`. A trace has its case `id`, unique `executionId`, `status` and
ordered `turns`. Status can be completed, partial, failed, timeout, cancelled
or unsupported. For failure before a trace exists, supply just the case ID
and terminal failure status. An observed turn carries the actual
`parentExecutionId`, `turn` and `status`. A completed turn also supplies
actual `scope`, `route`, `outcome`, `slotKeys` and `stateRef`. A failed turn
may supply just its parent execution ID, index and terminal failure status.
Indexes may have gaps, but cannot go backwards, repeat or exceed the number
of user turns.

Each declared eligible multi-turn case and every expected user turn stays in
the denominator. Missing/inconsistent reference checkpoints have separate
codes and cannot earn agreement. `transitionCounts` covers only cases with
valid checkpoint labels. A partial run stays partial even if every reported
turn matches. `all-turns-agree` is a local comparison of the supplied routing,
outcome and tracked state observations. Answer correctness, external review
and true execution provenance remain unverified. Exit zero means an aggregate
was produced; check case and turn counts before interpreting it.
