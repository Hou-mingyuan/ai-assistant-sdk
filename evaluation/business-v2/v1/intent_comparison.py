"""Offline route confusion counts for declared pure-intent holdout scenarios."""

from comparison_common import OUTCOMES, ROUTES, TERMINAL_FAILURES, compare_cases, run_cli
import readiness


NO_PREDICTION = "no-usable-prediction"
SDK_ROUTES = {"CHAT": "chat", "DATABASE": "database", "KNOWLEDGE": "knowledge",
              "MIXED": "hybrid", "CLARIFY": "clarify"}


def sdk_decision(case_id, scope, decision):
    """Project a router decision only. The caller supplies the effective execution scope."""
    route = decision.get("route") if isinstance(decision, dict) else None
    if not isinstance(route, str) or route not in SDK_ROUTES:
        raise ValueError("sdk-route-unrecognized")
    if not isinstance(case_id, str) or not isinstance(scope, dict):
        raise ValueError("sdk-observation-unbound")
    return {"id": case_id, "scope": scope.copy(), "status": "routed", "route": SDK_ROUTES[route]}


def _decision(row, obs):
    if readiness._candidate_gaps(row):
        return NO_PREDICTION, "reference-incomplete"
    if obs is None:
        return NO_PREDICTION, "missing-observation"
    status = obs.get("status")
    if status in TERMINAL_FAILURES and set(obs) == {"id", "status"}:
        return NO_PREDICTION, status
    expected_fields = {"id", "status", "scope", "route"}
    if status == "completed":
        expected_fields.add("outcome")
        if obs.get("outcome") not in OUTCOMES:
            return NO_PREDICTION, "observation-invalid"
    elif status != "routed" and status not in TERMINAL_FAILURES:
        return NO_PREDICTION, "observation-invalid"
    if set(obs) != expected_fields or obs["route"] not in ROUTES or not isinstance(obs["scope"], dict):
        return NO_PREDICTION, "observation-invalid"
    if obs["scope"] != row["scope"]:
        return NO_PREDICTION, "scope-mismatch"
    route = obs["route"]
    if status == "routed":
        return route, "route-only-agrees" if route == row["labels"]["expectedRoute"] else "route-mismatch"
    if status != "completed":
        # A failure after route selection preserves the actual recorded decision.
        return route, status
    if route != row["labels"]["expectedRoute"]:
        return route, "route-mismatch"
    if obs["outcome"] != row["labels"]["expectedOutcome"]:
        return route, "outcome-mismatch"
    return route, "route-and-outcome-agree"


def compare(dataset, observations):
    matrix = {r: dict.fromkeys((*ROUTES, NO_PREDICTION), 0) for r in ROUTES}

    def classify(row, _raw_line, obs):
        actual, code = _decision(row, obs)
        matrix[row["labels"]["expectedRoute"]][actual] += 1
        return code

    report = compare_cases(dataset, observations, "intent", classify, extra_statuses=("routed",))
    if not report["inputValid"]:
        return dict(report, routeMatrix=None, perRoute=None, macroF1=None)
    metrics = {}
    for route in ROUTES:
        tp = matrix[route][route]
        support = sum(matrix[route].values())
        predicted = sum(row[route] for row in matrix.values())
        metrics[route] = {
            "support": support, "predicted": predicted, "truePositive": tp,
            "falsePositive": predicted - tp, "falseNegative": support - tp,
            "recall": tp / support if support else None,
            "precision": tp / predicted if predicted else None,
            "f1": 2 * tp / (support + predicted) if support + predicted else None,
        }
    # A subset of the seven routes cannot establish the full macro metric.
    complete = all(m["support"] for m in metrics.values()) and "reference-incomplete" not in report["caseCounts"]
    macro = sum(m["f1"] for m in metrics.values()) / len(ROUTES) if complete else None
    return dict(report, routeMatrix=matrix, perRoute=metrics, macroF1=macro)


if __name__ == "__main__":
    raise SystemExit(run_cli(compare, __doc__))
