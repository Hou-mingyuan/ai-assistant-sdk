# Offline intent decision comparison

Pass immutable scenario and observation bytes to `intent_comparison.compare`.
The CLI takes an approved scenario file, reads the observation envelope on
stdin, and optionally writes an exclusively created aggregate with
`--report NEW_FILE`. Use the same exact dataset SHA-256 and case IDs as for
the DB and KB comparisons. Only eligible pure-intent holdout rows enter the
matrix. All splits are validated before selection.

For a recorded decision supply `id`, `scope`, `route` and `status: "routed"`.
Supply the actual effective scope. `sdk_decision(id, scope, rawDecision)`
projects the five SDK routes into the business contract, including
`MIXED` → `hybrid`. The seven business labels also include `form` and `page`;
the SDK adapter cannot produce these two labels. Capture their actual values
only at a host entry point that emits them.

A completed observation additionally requires the observed `outcome` and
`status: "completed"`. For failure, timeout, cancellation or unsupported work,
send the matching terminal status and ID. If a decision was actually observed
before the failure, include its scope and route to retain both facts.

Matrix rows are expected routes, columns are observed routes, with one extra
column for missing or unusable decisions. A wrong route is a false negative
for the expected class and a false positive for the predicted class. No usable
decision contributes a false negative only. Each eligible scenario contributes
once, even after failure. A correct route can accompany an incorrect outcome.
`caseCounts` records the terminal distinction; a routing-only record never
counts as a completed task.

Per-class precision and recall are null for a zero denominator. F1 is
`2*TP/(support+predicted)` when defined. Macro-F1 is the unweighted mean over
all seven specified routes, returned only when each has reference support
and no eligible reference is incomplete. A zero-size cohort has no macro-F1.
Interpret counts as a local diagnostic. The report provides no independent
approval, confidence interval, or production quality claim.
