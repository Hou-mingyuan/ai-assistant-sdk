"""Offline comparison of declared pure-DB holdout observations, without input logging."""

from collections import Counter
from decimal import Decimal
from fractions import Fraction

from comparison_common import OUTCOMES, ROUTES, TERMINAL_FAILURES, _decode, compare_cases, run_cli
import readiness


class ComparisonLimit(ValueError):
    pass


def _cell(value):
    # Typed keys prevent Python treating true as 1 and false as 0.
    if isinstance(value, (int, Decimal)) and not isinstance(value, bool):
        if isinstance(value, Decimal):
            digits = value.as_tuple()
            if len(digits.digits) > 4096 or abs(digits.exponent) > 4096:
                raise ComparisonLimit
        return ("number", Fraction(value))
    return (type(value).__name__, value)


def _perfect_match(edges):
    """Augment an assignment when an earlier row can use another candidate."""
    assigned = {}
    def assign(left, visited):
        for right in edges[left]:
            if right in visited:
                continue
            visited.add(right)
            if right not in assigned or assign(assigned[right], visited):
                assigned[right] = left
                return True
        return False

    return all(assign(left, set()) for left in range(len(edges)))


def _table_matches(expected, actual):
    if expected["columns"] != actual["columns"] or len(expected["rows"]) != len(actual["rows"]):
        return False
    tolerance = (_cell(expected["absoluteTolerance"])[1]
                 if expected["decimalComparison"] == "explicit-tolerance" else 0)
    if tolerance < 0:
        # An extremely small negative exponent-form tolerance can underflow
        # to negative zero in the structural validator's float parser.
        raise ComparisonLimit
    def typed(rows):
        return [tuple(_cell(v) for v in row) for row in rows]
    gold, observed = typed(expected["rows"]), typed(actual["rows"])
    ordered = expected["rowOrderMatters"]
    if not tolerance:
        return gold == observed if ordered else Counter(gold) == Counter(observed)
    def close(a, b):
        return all(x == y or (x[0] == y[0] == "number" and abs(x[1] - y[1]) <= tolerance)
                   for x, y in zip(a, b, strict=True))
    if ordered:
        return all(close(a, b) for a, b in zip(gold, observed))
    if len(gold) > 100:  # Maximum rows returned by SelectPlan.
        raise ComparisonLimit
    return _perfect_match([[i for i, r in enumerate(observed) if close(g, r)] for g in gold])


def _case(gold, obs):
    if obs is None:
        return "missing-observation"
    status = obs.get("status")
    if status in TERMINAL_FAILURES and set(obs) == {"id", "status"}:
        return status
    required = {"id", "status", "route", "outcome", "scope"}
    if (status != "completed" or not required <= obs.keys()
            or obs.keys() - required - {"table"} or not isinstance(obs["scope"], dict)
            or obs["route"] not in ROUTES or obs["outcome"] not in OUTCOMES):
        return "observation-invalid"
    labels = gold["labels"]
    if obs["scope"] != gold["scope"]:
        return "scope-mismatch"
    if obs["route"] != labels["expectedRoute"]:
        return "route-mismatch"
    if obs["outcome"] != labels["expectedOutcome"]:
        return "outcome-mismatch"
    table = obs.get("table")
    expected = labels.get("expectedDatabase")
    if obs["outcome"] != "answer":
        if "table" not in obs:
            return "negative-outcome-agrees"
        if obs["outcome"] != "no-results" or not isinstance(table, dict) or table.get("rows") != []:
            return "unexpected-result"
    if (not isinstance(table, dict) or set(table) != {"columns", "rows", "businessDefinitionVersion"}
            or not isinstance(table["columns"], list) or not table["columns"]
            or not all(isinstance(c, str) and c.strip() for c in table["columns"])
            or not isinstance(table["businessDefinitionVersion"], str) or not table["businessDefinitionVersion"].strip()
            or not isinstance(table["rows"], list)
            or not all(isinstance(r, list) and len(r) == len(table["columns"])
                       and all(v is None or isinstance(v, (str, int, Decimal)) for v in r)
                       for r in table["rows"])):
        return "observation-invalid"
    if expected is None:
        return "negative-outcome-agrees"  # no reference table for this no-results case
    if table["businessDefinitionVersion"] != expected["businessDefinitionVersion"]:
        return "business-version-mismatch"
    try:
        matches = _table_matches(expected, table)
    except ComparisonLimit:
        return "comparison-limit"
    if not matches:
        return "table-mismatch"
    return "table-matched" if obs["outcome"] == "answer" else "negative-outcome-agrees"


def _classify(row, raw_line, obs):
    database = row["labels"].get("expectedDatabase", {})
    if row["labels"]["expectedOutcome"] == "no-results" and database.get("rows"):
        return "reference-inconsistent"
    if readiness._candidate_gaps(row):
        return "reference-incomplete"
    return _case(_decode(raw_line), obs)


def compare(dataset, observations):
    return compare_cases(dataset, observations, "db", _classify)


def main():
    return run_cli(compare, __doc__)


if __name__ == "__main__":
    raise SystemExit(main())
