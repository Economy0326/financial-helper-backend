"""Aggregate the dated product trial and reconcile the separate prior spend."""
import argparse
import json
from pathlib import Path

from final_ai_metrics import read, summarize


def structured(folder, number):
    envelope = read(folder / f'{number}-create-reply.json') or {}
    for output in envelope.get('result', {}).get('output', []):
        for item in output.get('content', []):
            if item.get('type') == 'output_text':
                try:
                    return json.loads(item['text'])['result']
                except (KeyError, ValueError):
                    return {}
    return {}


def aggregate(root):
    result = summarize(root)
    cases = result['cases']
    evaluation = Path(__file__).with_name('final-13-evaluation.json')
    questions = {q['id']: q for q in read(evaluation)['cases']}
    search_reference = {row['id']: row['top'] for line in evaluation.with_name('final-13-search.jsonl').read_text(encoding='utf8').splitlines()
                        if (row := json.loads(line))['pass'] == 1}
    for case in cases:
        folder = root / case['id']
        passages = read(folder/'search-0.json')['result']['passages']
        top = [(p['url'], p['start'], p['end'], p['bodyHash']) for p in passages]
        required = questions[case['id']]['required']
        case['search'] = {
            'sameTop5': [list(p) for p in top] == search_reference[case['id']],
            'requiredSpans': len(required),
            'recoveredSpans': sum(any(url.endswith('=' + key) and a <= start and end <= b
                                      for url, a, b, _ in top) for key, start, end in required),
        }
        if 'follow' in case:
            case['duplicateFollow'] = read(folder/'repeated-follow.json')
            case['savedRead'] = read(folder/'read.json')
            case['print'] = read(folder/'print.json')
        for stage, slot in [('initial', 1), ('follow', 3)]:
            if stage not in case:
                continue
            draft = structured(folder, slot)
            verdict = structured(folder, slot + 1).get('verdict')
            case[stage].update(draftStatus=draft.get('status'), questions=len(draft.get('questions', [])),
                               independentVerdict=verdict)
        failures = [line.partition('guidance_failure ')[2].strip() for line in
                    (folder/'product.log').read_text(encoding='utf8', errors='replace').splitlines()
                    if 'guidance_failure stage=' in line]
        case['failureStages'] = failures
    previous = read(Path(__file__).with_name('final-13-ai-results.json'))
    result['previousPaidRequests'] = previous['paidRequests']
    previous_cost = previous['confirmedNanoUsdFromEnvelopes']
    assert previous_cost == result['freeze']['previousSpendNanoUsd']
    result['cumulativeFinalConfirmedNanoUsd'] = previous_cost + result['confirmedNanoUsdFromEnvelopes']
    result['cumulativeFinalConservativeNanoUsd'] = (result['cumulativeFinalConfirmedNanoUsd']
                                                     + result['unconfirmedReserveNanoUsd']
                                                     + previous['unconfirmedReserveNanoUsd'])
    assert result['cumulativeFinalConservativeNanoUsd'] <= 3_000_000_000
    if cases:
        ledger = read(root / cases[-1]['id'] / 'ledger.json')
        result['databaseConfirmedNanoUsd'] = sum(e['cost_nano_usd'] or 0 for e in ledger)
        assert result['databaseConfirmedNanoUsd'] == result['confirmedNanoUsdFromEnvelopes']
        result['databaseClaimedSlots'] = sum(bool(e['claimed']) for e in ledger)
        result['databaseClaimedAtZeroCost'] = sum(e['claimed'] and e['cost_nano_usd'] == 0 for e in ledger)
        result['databaseUnconfirmedNanoUsd'] = sum(e['reserved_nano_usd'] for e in ledger
                                                    if e['claimed'] and e['cost_nano_usd'] is None)
        assert result['databaseUnconfirmedNanoUsd'] == result['unconfirmedReserveNanoUsd']
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('archive', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    result = aggregate(args.archive)
    with args.output.open('x', encoding='utf8') as file:
        json.dump(result, file, indent=2, ensure_ascii=False)
        file.write('\n')
