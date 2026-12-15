# Offline mixed-task result comparison

Pass immutable scenario and observation bytes to `mixed_comparison.compare`.
The CLI reads an already approved scenario file and receives the observation
envelope on stdin. Use `--report NEW_FILE` for an exclusively created aggregate.
The common validator checks the entire dataset, its exact SHA-256 binding and
case IDs before selecting declared eligible mixed holdout cases.

Each observation carries its case `id`, actual effective `scope`, actual
`route` and `status`. Use `outcome` for completed, needs-clarification or
no-evidence observations. Keep partial, unavailable, failure, cancellation,
timeout and unsupported states distinct using `partial`, `unavailable`,
`failed`, `cancelled`, `timeout` and `unsupported`. A failure before a route
is observed needs only the ID and terminal status.

`sdk_parent(id, actual_scope, task_result, outcome=...)` projects the native
route and task state. A completed outcome must come from the observed run,
including for an empty DB result. The adapter does not infer branch outcomes
from the HTTP status, display Markdown, answer prose or step names.

To attach child observations, supply a bounded opaque parent `executionId`
(or the adapter's `execution_id` argument). Use the actual correlation from
the approved execution harness. Each child under `database` or `knowledge`
must carry both the same case ID and its recorded `parentExecutionId`.
This distinguishes retries of the same case in the same scope.
The parent execution reference must be unique in the submitted cohort. Reusing
one execution for multiple cases invalidates the envelope before any scores
are emitted. Namespace the captured reference if the host uses per-session IDs.
Completed children carry their own effective scope, route
and outcome, using the [DB](DB_COMPARISON.md) and [KB](KB_COMPARISON.md)
contracts. Preserve `skipped` or `unverified` with only the child ID and
status plus the binding when a dependency did not run or its result could not be attested.
Capture the typed rows, active business-definition version, ranked references
and cited sources from the same execution in approved memory. The public task
response alone cannot supply all of these observations.

For reviewed mixed answers, project the citations in memory before adding
the references to the KB child.

```python
from sdk_citations import checked_references

audit = checked_references(search_result, task_result, route="MIXED")
knowledge_child.update(audit["references"])
```

The [strict projection](KB_COMPARISON.md#check-exact-quotes-before-projecting-references)
checks `source="database"` against the preserved `databaseResult` starting
at offset zero. Its `databaseQuoteCount` is separate from KB hits. A table
quote alone earns no knowledge hits and cannot stand in for the typed DB
comparison. Keep the original parent status and execution binding when a
child cannot be verified.

Each eligible case contributes once to the task counts and once to each of the
two child distributions. A mismatched parent scope or route blocks attribution
of both child results. A missing, invalid or stale child cannot erase a valid
sibling. A partial task stays partial even when both observed component checks
agree. A negative mixed reference supplies no independent child terminal labels;
`negative-outcome-only` refers solely to agreement with the parent route and
outcome. For data-bearing expected answers, `both-component-checks-agree`
requires a completed parent, an exact DB comparison under the declared rules
and complete versioned KB reference coverage. It does not score the combined
conclusion, claim support or actual chunk membership. Independent business and
provider acceptance remain separate. Reports always carry `qualityClaim=none`.
