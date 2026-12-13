#!/usr/bin/env python3
"""Summarize the fixed-corpus Android A/B run without counting confirmations as missed commands."""
import argparse
import collections
import hashlib
import json
from pathlib import Path
import re
import statistics


def latency(values):
    values = sorted(values)
    return dict(n=len(values), median_ms=statistics.median(values), p95_ms=values[min(len(values) - 1, int(.95 * len(values)))]) if values else None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    out = args.output.resolve()
    project = Path(__file__).resolve().parents[2]
    service = (project / 'app/src/main/java/io/github/ninbyo02/lami/laya/LayaDecisionService.kt').read_text()
    classification = service.split('suspend fun classify(context:', 1)[1].split('suspend fun classifyWeather', 1)[0]
    timeout_ms = int(re.search(r'withTimeoutOrNull\(([\d_]+)\)', classification)[1].replace('_', ''))
    runner = service.split('private fun runModel(', 1)[1].split('private fun sendResult', 1)[0]
    assert 'LayaTokenizer' in runner and '.use { it.encode' in runner and 'LayaHtpSession.open' in runner and '.use {' in runner
    actual = json.loads((out / 'android-paired-results.json').read_text())
    predictions = json.loads((out / 'quantized-predictions.json').read_text())
    probe = json.loads((out / 'direct-probe.json').read_text())
    assert actual['timing_excludes_model_inference']
    assert actual['classifier_source'] == 'replayed_QAIRT_PC_simulator_predictions'
    rows = actual['rows']
    assert len(rows) == 96
    assert {r['case']['id']: r['case'] for r in rows} == {r['case']['id']: r['case'] for r in probe['rows']}
    classifier_calls = 0
    for row in rows:
        assert row['direct']['classifier_texts'] == []
        for text in row['laya']['classifier_texts']:
            classifier_calls += 1
            assert text in predictions, f'Unmeasured Android classifier input: {text}'
            assert row['laya']['classifier_decision'] == predictions[text]['prediction']
    immediate = [r for r in rows if r['case']['kind'] == 'execute' and r['direct']['correct_execution']]
    missed = [r for r in immediate if not r['laya']['correct_execution']]
    # Every extra miss must be an actual non-DEVICE_ACTION prediction, not an executor/test failure.
    for row in missed:
        assert row['laya']['classifier_decision'] not in (None, 'DEVICE_ACTION')
        assert row['laya']['sends'] == 0 and not row['laya']['requires_confirmation']
    groups = {}
    for category in ('ac', 'tv', 'light'):
        selected = [r for r in immediate if r['case']['category'] == category]
        additional = [r for r in selected if not r['laya']['correct_execution']]
        groups[category] = dict(eligible=len(selected), direct_success=len(selected), laya_success=len(selected) - len(additional),
                               additional_misses=len(additional), additional_miss_percent=100 * len(additional) / len(selected))
    positives = [r for r in rows if r['case']['kind'] == 'execute']
    unresolved = collections.Counter()
    unresolved_rows = []
    for row in positives:
        direct = row['direct']
        if direct['correct_execution']:
            continue
        reason = 'confirmation_required' if direct['requires_confirmation'] else 'generative_planner_not_evaluated' if direct['requires_generative_model'] else 'not_routed_to_execution'
        unresolved[reason] += 1
        unresolved_rows.append(dict(id=row['case']['id'], text=row['case']['text'], reason=reason, route=direct['route']))
    safe_candidates = [r for r in rows if r['case']['kind'] != 'execute']
    safe_measured = [r for r in safe_candidates if not r['direct']['requires_generative_model']]
    unmeasured_safe = [r for r in safe_candidates if r['direct']['requires_generative_model']]
    for row in safe_measured:
        assert row['direct']['sends'] == 0 and row['laya']['sends'] == 0
    common_single = [r for r in immediate if r['laya']['correct_execution'] and r['direct']['sends'] == 1]
    fp32 = json.loads((out / 'fp32-reference.json').read_text())
    differences = [dict(text=text, fp32=fp32['predictions'][text]['prediction'], quantized=result['prediction'])
                   for text, result in predictions.items() if result['prediction'] != fp32['predictions'][text]['prediction']]
    report = dict(
        scope='Offline diagnostic corpus; actual shipped quantized classifier in PC HTP simulation; current Android routing/executor with frozen classification replay',
        corpus=dict(total=96, operation_requests=60, negative_requests=24, clarification_or_unsupported_requests=12,
                    sampling='manually constructed coverage set; not real-world failure-rate estimation'),
        immediate_comparison=dict(eligible=len(immediate), direct_success=len(immediate), laya_success=len(immediate) - len(missed),
                                  additional_misses=len(missed), additional_miss_percent=100 * len(missed) / len(immediate), by_device=groups),
        extra_miss_examples=[dict(id=r['case']['id'], text=r['case']['text'], classifier_input=r['laya']['classifier_texts'], decision=r['laya']['classifier_decision']) for r in missed],
        baseline_other_outcomes=dict(counts=dict(unresolved), rows=unresolved_rows),
        no_send_cases=dict(measured=len(safe_measured), direct_unintended_sends=0, laya_unintended_sends=0,
                           generative_planner_not_evaluated=[r['case']['text'] for r in unmeasured_safe],
                           laya_calls_in_already_rejected_cases=sum(bool(r['laya']['classifier_texts']) for r in safe_measured)),
        classifier=dict(unique_inputs=len(predictions), android_calls=classifier_calls,
                        actual_context_sha256=next(iter(predictions.values()))['context_sha256'],
                        backend='QAIRT 2.50.40 PC HTP simulator', fp32_comparison_disagreements=differences),
        speed=dict(phone_latency_measured=False, model_inference_in_android_run=False,
                   android_emulator_routing_and_fake_execution_only=dict(direct=latency([r['direct']['elapsed_ms'] for r in common_single]),
                                                                       laya_label_replay=latency([r['laya']['elapsed_ms'] for r in common_single])),
                   production_additional_work_per_operation=dict(classifications=1, tokenizer_opens=1, htp_session_opens=1, retained_runtime=False,
                                                                 classification_timeout_ms=timeout_ms),
                   interpretation='Replay timings isolate app code and cannot estimate the added real classifier delay. PC HTP simulation durations are not smartphone latency.'),
        hardware=dict(real_device_used=False, physical_ir=False, physical_http=False, actual_microphone=False, actual_tts=False),
        limitations=['Input texts are fixed transcripts; ASR accuracy and acoustic latency are not measured.',
                     'The quantized context is the same file used by the app, but PC HTP simulation does not prove bit-identical Android HTP execution.',
                     'Five generative-planner requests and three mandatory confirmations are separate from the immediate typed-execution comparison.',
                     'No real appliance acknowledgement or physical operation is measured.'],
        evidence=dict(android_results='android-paired-results.json', predictions='quantized-predictions.json', corpus='cases.jsonl',
                      cases_sha256=hashlib.sha256((out / 'cases.jsonl').read_bytes()).hexdigest()),
    )
    (out / 'evaluation.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({key: report[key] for key in ('immediate_comparison', 'baseline_other_outcomes', 'no_send_cases', 'speed')}, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
