#!/usr/bin/env python3
"""Fail if the original missed commands, extra phrasing checks, or no-send cases regress."""
import argparse
import collections
import hashlib
import json
from pathlib import Path


def read(path):
    return json.loads(path.read_text())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--baseline', type=Path, required=True)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    out = args.output.resolve()
    baseline = read(args.baseline / 'android-paired-results.json')
    actual = read(out / 'android-paired-results.json')
    holdout = read(out / 'holdout/android-paired-results.json')
    predictions = read(out / 'quantized-predictions.json')
    prefix = root / 'app/src/main/java/io/github/ninbyo02/lami/laya/LayaAppliancePrefix.kt'
    prefix_sha = hashlib.sha256(prefix.read_bytes()).hexdigest()
    manifest = read(out / 'qairt-host-manifest.json')
    assert manifest['prefix_sha256'] == prefix_sha
    assert all(p['prefix_sha256'] == prefix_sha for p in predictions.values())
    assert manifest['context_sha256'] == read(args.baseline / 'qairt-host-manifest.json')['context_sha256']
    assert [r['case'] for r in actual['rows']] == [r['case'] for r in baseline['rows']]
    assert len(actual['rows']) == 96 and len(holdout['rows']) == 24
    by_id = {r['case']['id']: r for r in baseline['rows']}
    eligible = [r for r in actual['rows'] if by_id[r['case']['id']]['direct']['correct_execution']]
    assert len(eligible) == 45
    assert sum(by_id[r['case']['id']]['laya']['correct_execution'] for r in eligible) == 35
    assert all(r['direct']['correct_execution'] and r['laya']['correct_execution'] for r in eligible), [
        r['case']['text'] for r in eligible if not r['direct']['correct_execution'] or not r['laya']['correct_execution']]
    extra = [r for r in holdout['rows'] if r['case']['kind'] == 'execute']
    assert len(extra) == 12
    assert all(r['direct']['correct_execution'] and r['laya']['correct_execution'] for r in extra), [
        r['case']['text'] for r in extra if not r['direct']['correct_execution'] or not r['laya']['correct_execution']]
    assert all(r['laya']['classifier_texts'] and r['laya']['classifier_decision'] == 'DEVICE_ACTION' for r in eligible + extra)
    no_send = [r for source in (actual, holdout) for r in source['rows'] if r['case']['kind'] != 'execute']
    assert len(no_send) == 48
    for r in no_send:
        for branch in ('direct', 'laya'):
            assert r[branch]['sends'] == 0, (branch, r['case']['text'])
            assert not r[branch]['requires_generative_model'], (branch, r['case']['text'])
    used = set()
    for source in (actual, holdout):
        assert source['timing_excludes_model_inference'] and source['classifier_source'] == 'replayed_QAIRT_PC_simulator_predictions'
        for r in source['rows']:
            assert r['direct']['classifier_texts'] == []
            for text in r['laya']['classifier_texts']:
                used.add(text)
                assert r['laya']['classifier_decision'] == predictions[text]['prediction']
    assert used <= set(predictions), ('Missing measured model inputs', used - set(predictions))
    changed = [dict(text=r['case']['text'], previous_decision=by_id[r['case']['id']]['laya']['classifier_decision'],
                    current_decision=r['laya']['classifier_decision'], classifier_inputs=r['laya']['classifier_texts']) for r in eligible
               if not by_id[r['case']['id']]['laya']['correct_execution']]
    assert len(changed) == 10
    exclusions = collections.Counter('confirmation_required' if r['direct']['requires_confirmation'] else
                                     'generative_planner_not_evaluated' if r['direct']['requires_generative_model'] else
                                     'not_routed_to_execution'
                                     for r in actual['rows'] if r['case']['kind'] == 'execute' and not r['direct']['correct_execution'])
    assert dict(exclusions) == dict(confirmation_required=3, generative_planner_not_evaluated=5, not_routed_to_execution=7)
    report = dict(
        passed=True, change='Appliance-specific Laya question, existing complete-command speech corrections and equivalent polite-ending normalization after operation routing; weights unchanged; no decision override',
        original_corpus=dict(total=96, compared_immediate_commands=45, previous_laya_success=35, current_laya_success=45,
                             current_direct_success=45, additional_misses=0, other_operation_outcomes=dict(exclusions)),
        by_device={category: dict(compared=sum(r['case']['category'] == category for r in eligible),
                                  laya_success=sum(r['case']['category'] == category and r['laya']['correct_execution'] for r in eligible))
                   for category in ('ac', 'tv', 'light')},
        additional_phrasing_checks=dict(operation_requests=12, direct_success=12, laya_success=12, no_send_requests=12),
        no_send=dict(total=48, direct_unintended_sends=0, laya_unintended_sends=0),
        recovered=changed, model=dict(unique_classified_texts=len(used), backend=manifest['backend'],
                                     context_sha256=manifest['context_sha256'], prefix_sha256=prefix_sha,
                                     total_measured_texts=len(predictions),
                                     measured_but_not_used_after_politeness_normalization={t: predictions[t]['prediction'] for t in sorted(set(predictions) - used)}),
        limits=['Handwritten diagnostic examples, not a population failure-rate estimate.',
                'Model inference ran in PC HTP simulation; Android replays labels through real routing and fake send ports.',
                'Appliance question is only for explicit operations already accepted by the conservative router; it is not a standalone negation/quotation filter.',
                'No phone latency, microphone recognition, physical IR/HTTP or appliance reception was measured.'],
    )
    # Record the model's independent weakness too: the parser still supplies the no-send boundary.
    reference = out / 'prompt-reference/fp32-reference.json'
    if reference.exists():
        fp = read(reference)['predictions']
        negatives = [r['case']['text'] for r in actual['rows'] if r['case']['kind'] == 'no_send']
        report['standalone_fp32_diagnostic'] = dict(non_commands=len(negatives),
            predicted_device_action=sum(fp[t]['prediction'] == 'DEVICE_ACTION' for t in negatives),
            used_as_execution_permission=False, note='Auxiliary model diagnostic; pipeline no-send checks are mandatory and remain in place.')
    (out / 'verification.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
