# Offline pure-DB result comparison

Use `db_comparison.compare(dataset_bytes, observation_bytes)` in the approved
evaluation process. For the CLI, pipe the observation envelope from that process
to standard input. The positional argument is an already approved, sanitized
scenario file. An optional `--report new-file.json` exclusively creates an
aggregate report. Use a pipe or the in-memory API for actual result rows.

The envelope has two keys. `datasetSha256` is the digest of the exact UTF-8
scenario file used for the run. `cases` is an array with at most one final
observation per eligible case. Generate observations from the actual execution
state, including its effective scope and business version. Copying these values
from the expected labels would conceal a mismatch.

| Observation | Required fields |
| --- | --- |
| Failed, timed out, cancelled, or unsupported | `id`, `status` (one of `failed`, `timeout`, `cancelled`, `unsupported`) |
| Completed | `id`, `status: "completed"`, `route`, `outcome`, and the five-field `scope` from the business contract |
| Completed with a table | Also include `table` with ordered `columns`, arrays of `rows`, and the observed `businessDefinitionVersion` |

The comparator validates the whole scenario file before selecting pure DB
holdout cases with the two eligible provenance declarations defined by readiness.py.
It rejects provenance conflicts in the observation mapping (duplicate,
unselected, or unknown case IDs) and mismatched snapshot digests. A missing
observation remains in the eligible denominator. The top-level `inputValid`
describes decoding, dataset validation and envelope alignment. Exit 0 means
an aggregate was produced. Inspect `caseCounts` for individual malformed
observations, incomplete reference cases, missing observations and mismatches.
The distributions of expected outcomes and observed statuses each include the
entire eligible cohort, even if a case also has a reference gap.

Exact-string tables preserve spelling, column order and duplicate rows.
In explicit-tolerance mode, encode quantities as JSON numbers and identifiers
as strings. Only numeric cells receive absolute tolerance. Numeric comparisons
use the exact decimal input, and unordered comparison requires a one-to-one
match. For a positive tolerance, unordered tables above the SDK limit of 100
rows are recorded as `comparison-limit`. Decimal tokens above 4096 digits or
with an absolute exponent above 4096 are also outside this comparator's range.

An agreed negative outcome only compares the declared route, scope and terminal
outcome. It does not evaluate the wording of a refusal, the appropriateness of
a clarification, or whether a real database was empty. Likewise, matching table
values alone cannot verify query grain, predicates, data snapshot identity,
reviewer independence or source approval. Those checks belong to external
acceptance. A report always carries `qualityClaim: "none"` and
`acceptanceReady: false`.
