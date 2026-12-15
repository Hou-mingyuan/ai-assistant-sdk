import copy
import hashlib
import json
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import unittest

import multiturn_comparison as mt
from test_readiness import candidate, encoded, fixture


TEST_KEY = secrets.token_bytes(32)


def dump(v):
    return json.dumps(v, ensure_ascii=False).encode()


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def scenario(index=0):
    row = candidate("multi-turn", index)
    row["turns"].insert(1, {"role": "assistant", "text": "合成澄清"})
    row["turns"].append({"role": "user", "text": f"合成第三轮 {index}"})
    ref = {"id":row["id"], "turns":[]}
    obs = {"id":row["id"], "executionId":f"run-{index}", "status":"completed", "turns":[]}
    for i,(action,route,outcome) in enumerate((
            ("start","clarify","clarification"),("refine","database","answer"),("retain","database","answer")),1):
        slots = {k:k+"-fixture" for k in row["labels"]["requiredSlots"] if i != 1 or k != "region"}
        state = mt.project_slots(slots, TEST_KEY)
        point = dict(turn=i, transition=action, route=route, outcome=outcome, **state)
        ref["turns"].append(point)
        obs["turns"].append(dict(turn=i,route=route,outcome=outcome,**copy.deepcopy(state),
                                 status="completed",scope=copy.deepcopy(row["scope"]),
                                 parentExecutionId=obs["executionId"]))
    return row,ref,obs


def temporal_scenario():
    row, ref, obs = scenario()
    anchors = [
        "2025-06-30T15:59:59Z",
        "2025-06-30T16:00:00+00:00",
        "2025-06-30T16:00:00.123456789Z",
    ]
    row["scope"]["asOf"] = anchors[0]
    for point, event, anchor in zip(ref["turns"], obs["turns"], anchors):
        point["asOf"] = anchor
        event["scope"] = {**row["scope"], "asOf": anchor}
    # The final event uses a different offset spelling but the same exact instant.
    obs["turns"][-1]["scope"]["asOf"] = "2025-06-30T18:00:00.123456789+02:00"
    return row, ref, obs


def inputs(rows, references, observations):
    data = encoded(fixture()+rows)
    refs = dump(dict(datasetSha256=digest(data),cases=references))
    obs = dump(dict(datasetSha256=digest(data),referenceSha256=digest(refs),cases=observations))
    return data,refs,obs


class MultiTurnComparisonTest(unittest.TestCase):
    def test_five_turn_topic_reset_rejects_a_stale_filter_even_when_last_turn_recovers(self):
        row,ref,obs=scenario()
        row["turns"].extend([{"role":"user","text":"合成换题：查询制度"},
                             {"role":"user","text":"合成跟进：仍按这版制度"}])
        row["labels"] = copy.deepcopy(candidate("kb")["labels"])
        row["labels"]["requiredSlots"]=["policyVersion"]
        current=mt.project_slots({"policyVersion":"v2"}, TEST_KEY)
        stale=mt.project_slots({"policyVersion":"v2","region":"east"}, TEST_KEY)
        for i,action in ((4,"reset"),(5,"retain")):
            ref["turns"].append(dict(turn=i,transition=action,route="knowledge",outcome="answer",**current))
            obs["turns"].append(dict(turn=i,parentExecutionId=obs["executionId"],scope=row["scope"],
                                     status="completed",route="knowledge",outcome="answer",**current))
        result=mt.compare(*inputs([row],[ref],[obs]))
        self.assertEqual(result["caseCounts"],{"all-turns-agree":1})
        obs["turns"][3].update(stale)
        result=mt.compare(*inputs([row],[ref],[obs]))
        self.assertEqual(result["expectedUserTurns"],5)
        self.assertEqual(result["turnCounts"],{"turn-agrees":4,"slot-set-mismatch":1})
        self.assertEqual(result["transitionCounts"]["reset"],{"slot-set-mismatch":1})
        self.assertEqual(result["caseCounts"],{"turn-checks-incomplete":1})

    def test_all_turns_agree_only_when_earlier_state_and_final_turn_agree(self):
        row,ref,obs=scenario()
        result=mt.compare(*inputs([row],[ref],[obs]))
        self.assertEqual(result["caseCounts"],{"all-turns-agree":1})
        self.assertEqual(result["expectedUserTurns"],3)
        obs["turns"][1]["stateRef"]="a"*64
        result=mt.compare(*inputs([row],[ref],[obs]))
        self.assertEqual(result["caseCounts"],{"turn-checks-incomplete":1})
        self.assertEqual(result["turnCounts"],{"turn-agrees":2,"state-mismatch":1})
        self.assertEqual(result["transitionCounts"]["refine"],{"state-mismatch":1})
        self.assertNotIn("a"*64,json.dumps(result))

    def test_missing_middle_and_cancelled_conversation_keep_every_expected_turn(self):
        r1,e1,o1=scenario(); r2,e2,o2=scenario(2)
        del o1["turns"][1]
        o1["status"]="partial"
        o2={"id":r2["id"],"status":"cancelled"}
        result=mt.compare(*inputs([r1,r2],[e1,e2],[o1,o2]))
        self.assertEqual(result["expectedUserTurns"],6)
        self.assertEqual(result["turnCounts"],{"missing-turn":4,"turn-agrees":2})
        self.assertEqual(result["caseCounts"],{"partial":1,"cancelled":1})

    def test_reordered_duplicate_wrong_parent_or_noninteger_turn_invalidates_transcript(self):
        row,ref,obs=scenario()
        for turns in (obs["turns"][::-1], [obs["turns"][0]]*2,
                      [{**obs["turns"][0],"parentExecutionId":"private-other"}],
                      [{**obs["turns"][0],"turn":True}]):
            r=mt.compare(*inputs([row],[ref],[{**obs,"turns":turns}]))
            self.assertEqual(r["turnCounts"],{"transcript-invalid":3})
            self.assertEqual(r["caseCounts"],{"transcript-invalid":1})
            self.assertNotIn("private-other",json.dumps(r))

    def test_wrong_scope_route_or_outcome_and_unexpected_fields_never_score(self):
        row,ref,obs=scenario()
        for change,code in (({"scope":{}},"scope-mismatch"),({"route":"page"},"route-mismatch"),
                            ({"outcome":"refusal"},"outcome-mismatch"),({"raw":"private"},"turn-invalid")):
            trial=copy.deepcopy(obs);trial["turns"][2].update(change)
            r=mt.compare(*inputs([row],[ref],[trial]))
            self.assertEqual(r["turnCounts"][code],1)
            self.assertEqual(r["transitionCounts"]["retain"],{code:1})
        obs["turns"][2]={"turn":3,"parentExecutionId":obs["executionId"],"status":"timeout"}
        r=mt.compare(*inputs([row],[ref],[obs]))
        self.assertEqual(r["caseCounts"],{"turn-checks-incomplete":1})
        self.assertEqual(r["turnCounts"]["timeout"],1)

    def test_temporal_scope_allows_cross_midnight_and_equivalent_offsets(self):
        row, ref, obs = temporal_scenario()
        result = mt.compare(*inputs([row], [ref], [obs]))
        self.assertEqual(result["caseCounts"], {"all-turns-agree": 1})
        self.assertEqual(result["turnCounts"], {"turn-agrees": 3})

    def test_temporal_scope_keeps_principal_and_exact_fraction_bound(self):
        row, ref, obs = temporal_scenario()
        obs["turns"][1]["scope"]["asOf"] = "2025-06-30T15:59:59Z"
        result = mt.compare(*inputs([row], [ref], [obs]))
        self.assertEqual(result["turnCounts"]["scope-mismatch"], 1)
        obs["turns"][1]["scope"]["asOf"] = ref["turns"][1]["asOf"]
        obs["turns"][2]["scope"]["fixturePrincipal"] = "other-principal"
        result = mt.compare(*inputs([row], [ref], [obs]))
        self.assertEqual(result["turnCounts"]["scope-mismatch"], 1)
        obs["turns"][2]["scope"]["fixturePrincipal"] = row["scope"]["fixturePrincipal"]
        obs["turns"][2]["scope"]["asOf"] = "2025-06-30T18:00:00.123456788+02:00"
        result = mt.compare(*inputs([row], [ref], [obs]))
        self.assertEqual(result["turnCounts"]["scope-mismatch"], 1)

    def test_temporal_reference_requires_every_valid_monotonic_checkpoint_and_anchor(self):
        row, ref, obs = temporal_scenario()
        for mutation in (
                lambda point: point.pop("asOf"),
                lambda point: point.update(unexpected="value"),
                lambda point: point.update(asOf="2025-06-30T16:00:00"),
                lambda point: point.update(asOf="2025-06-30T16:00:00.000000000+24:00"),
                lambda point: point.update(asOf="2025-06-30T16:00:00." + "1" * 101 + "Z")):
            trial = copy.deepcopy(ref)
            mutation(trial["turns"][1])
            result = mt.compare(*inputs([row], [trial], [obs]))
            self.assertEqual(result["caseCounts"], {"reference-invalid": 1})
        trial = copy.deepcopy(ref)
        trial["turns"][1]["asOf"] = "2025-06-30T15:59:58Z"
        result = mt.compare(*inputs([row], [trial], [obs]))
        self.assertEqual(result["caseCounts"], {"reference-invalid": 1})
        trial = copy.deepcopy(ref)
        trial["turns"][0]["asOf"] = "2025-06-30T15:59:58Z"
        result = mt.compare(*inputs([row], [trial], [obs]))
        self.assertEqual(result["caseCounts"], {"reference-invalid": 1})

    def test_legacy_reference_keeps_fixed_scope_as_of_semantics(self):
        row, ref, obs = scenario()
        obs["turns"][1]["scope"]["asOf"] = "2025-06-30T16:00:00Z"
        result = mt.compare(*inputs([row], [ref], [obs]))
        self.assertEqual(result["turnCounts"]["scope-mismatch"], 1)

    def test_reference_must_cover_all_turns_and_match_dataset_final_labels(self):
        row,ref,obs=scenario()
        r=mt.compare(*inputs([row],[],[obs]))
        self.assertEqual(r["turnCounts"],{"reference-incomplete":3})
        for points in (ref["turns"][:2],ref["turns"][:-1]+[{**ref["turns"][-1],"route":"knowledge"}]):
            r=mt.compare(*inputs([row],[{**ref,"turns":points}],[obs]))
            self.assertEqual(r["turnCounts"],{"reference-invalid":3})
        ref["turns"][2]["transition"]="reset"
        ref["turns"][2]["stateRef"]="9"*64
        obs["turns"][2]["stateRef"]=obs["turns"][1]["stateRef"]
        r=mt.compare(*inputs([row],[ref],[obs]))
        self.assertEqual(r["transitionCounts"]["reset"],{"state-mismatch":1})

    def test_reference_cannot_label_a_changed_slot_projection_as_retained(self):
        row,ref,obs=scenario()
        ref["turns"][2]["stateRef"]="c"*64
        obs["turns"][2]["stateRef"]="c"*64
        r=mt.compare(*inputs([row],[ref],[obs]))
        self.assertEqual(r["caseCounts"],{"reference-invalid":1})

    def test_keyed_slot_projection_ignores_map_order_but_preserves_exact_values(self):
        key=TEST_KEY
        state={"region":"华东","basis":"paid"}
        ref=mt.project_slots(state,key)
        self.assertEqual(ref,mt.project_slots(dict(reversed(list(state.items()))),key))
        self.assertNotEqual(ref,mt.project_slots({**state,"basis":"ordered"},key))
        self.assertNotEqual(ref,mt.project_slots(state, secrets.token_bytes(32)))
        self.assertNotEqual(mt.project_slots({},key),mt.project_slots({"region":""},key))
        with self.assertRaisesRegex(ValueError,"^state-slots-invalid$"):
            mt.project_slots({"private":None},key)

    def test_missing_required_slot_cannot_be_omitted_from_both_gold_and_observation(self):
        row,ref,obs=scenario()
        obs["turns"][-1]["slotKeys"].remove("region")
        result=mt.compare(*inputs([row],[ref],[obs]))
        self.assertEqual(result["turnCounts"]["slot-set-mismatch"],1)
        for point in ref["turns"][1:]:
            point["slotKeys"].remove("region")
        result=mt.compare(*inputs([row],[ref],[obs]))
        self.assertEqual(result["caseCounts"],{"reference-invalid":1})

    def test_reused_run_or_unselected_reference_suppresses_partial_counts(self):
        r1,e1,o1=scenario(); r2,e2,o2=scenario(2)
        o2["executionId"]=o1["executionId"]
        for rows,refs,obs,gap in (([r1,r2],[e1,e2],[o1,o2],"observation-execution-conflict"),
                                   ([r1],[e1,e2],[o1],"reference-case-unselected"),
                                   ([r1],[e1,e1],[o1],"reference-case-invalid")):
            r=mt.compare(*inputs(rows,refs,obs))
            self.assertFalse(r["inputValid"])
            self.assertEqual(r["gap"],gap)
            self.assertIsNone(r["turnCounts"])
            self.assertIsNone(r["caseCounts"])

    def test_snapshots_and_whole_dataset_leak_gate(self):
        row,ref,obs=scenario()
        data,refs,wire=inputs([row],[ref],[obs])
        self.assertEqual(mt.compare(data,refs+b" ",wire)["gap"],"reference-binding-mismatch")
        duplicate=copy.deepcopy(row);duplicate["split"]="dev"
        self.assertEqual(mt.compare(*inputs([row,duplicate],[ref],[obs]))["gap"],"dataset-invalid")
        bad=refs.replace(digest(data).encode(),b"9"*64)
        wire=dump({**json.loads(wire),"referenceSha256":digest(bad)})
        self.assertEqual(mt.compare(data,bad,wire)["gap"],"reference-dataset-mismatch")

    def test_cli_exclusive_aggregate_and_no_state_ref_echo(self):
        row,ref,obs=scenario()
        data,refs,wire=inputs([row],[ref],[obs])
        with tempfile.TemporaryDirectory(prefix="b70-multi-") as d:
            ds,labels,out=[Path(d)/n for n in ("synthetic.jsonl","synthetic.json","report.json")]
            ds.write_bytes(data);labels.write_bytes(refs)
            cmd=[sys.executable,"-B",mt.__file__,str(ds),"--expectations",str(labels),"--report",str(out)]
            first=subprocess.run(cmd,input=wire,capture_output=True,check=True)
            stored=out.read_bytes()
            self.assertEqual(json.loads(first.stdout),json.loads(stored))
            for word in (row["id"],obs["executionId"],obs["turns"][0]["stateRef"]):
                self.assertNotIn(word.encode(),stored)
            self.assertNotEqual(subprocess.run(cmd,input=wire,capture_output=True).returncode,0)
            self.assertEqual(out.read_bytes(),stored)
