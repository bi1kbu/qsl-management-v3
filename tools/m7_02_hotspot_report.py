"""Summarize the bounded writer diagnostic separately from ordinary-package measurements."""

from collections import Counter
from datetime import datetime
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PRIVATE = ROOT / '.dev/m7-02-mysql-hotspots'


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def stats(nanos):
    import math
    import statistics
    values = sorted(n / 1e6 for n in nanos)
    return {'count': len(values), 'medianMs': statistics.median(values),
            'p95Ms': values[math.ceil(len(values) * .95) - 1], 'maxMs': max(values),
            'totalSeconds': sum(values) / 1000}


def main():
    p = read(PRIVATE / 'environment.json')
    checks = read(PRIVATE / 'hotspot-checks.json')
    value = read(PRIVATE / 'hotspot-result.json')
    restored = read(PRIVATE / 'source-restored.json')
    assert checks['passed'] and value['state'] == 'COMPLETED'
    assert restored['sourceRunId'] == p['sourceRunId'] and restored['ordinaryProbeUnavailable']
    paths = [path for path in (ROOT / 'docs/delivery/evidence').glob('m7-02-writers-*.json')
             if read(path)['runId'] == p['runId']]
    assert len(paths) == 1
    writer = read(paths[0])
    assert writer['passed'] and writer['successfulResponses'] == 100
    writer['diagnosticOnly'] = True
    writer['ordinaryPackage'] = False
    writer['purpose'] = 'Bounded CPU and queue diagnosis; not an ordinary-package benchmark.'
    paths[0].write_text(json.dumps(writer, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    samples = value['samples']
    thread_cpu, frames = Counter(), Counter()
    for row in samples:
        for thread in row['topThreads']:
            thread_cpu[thread['name']] += thread['cpuNanos'] / 1e9
            frames.update(set(f for f in thread['stack'] if f.startswith(('run.halo.', 'com.bi1kbu.'))))
    process = sum(s['processCpuNanos'] for s in samples) / 1e9
    jit = sum(v for k, v in thread_cpu.items() if k.startswith('JIT Compilation Thread'))
    windows = []
    for lower, upper in ((0, 30), (30, 60), (60, 120), (120, 180)):
        rows = [s for s in samples if lower <= s['elapsedSeconds'] < upper]
        windows.append({'fromSeconds': lower, 'toSeconds': upper, 'samples': len(rows),
                        'processCpuSeconds': sum(s['processCpuNanos'] for s in rows) / 1e9,
                        'capturedJitCpuSeconds': sum(t['cpuNanos'] for s in rows for t in s['topThreads']
                                                   if t['name'].startswith('JIT Compilation Thread')) / 1e9})
    timings = value['qsoTimings']
    queue = stats([t['queueNanos'] for t in timings])
    active = stats([t['activeNanos'] for t in timings])
    first_gc = {g['name']: g for g in samples[0]['gc']}
    # Only the timing envelope containing all writes is identified; there is no request-level join.
    finished = datetime.fromisoformat(checks['writersFinishedAt'])
    writer_rows = [s for s in samples if datetime.fromisoformat(s['at'].replace('Z', '+00:00')) <= finished]
    output = {'runId': p['runId'], 'sourceRunId': p['sourceRunId'], 'diagnosticOnly': True, 'passed': True,
              'checks': checks, 'restored': restored, 'rawSha256': hashlib.sha256((PRIVATE / 'hotspot-result.json').read_bytes()).hexdigest(),
              'writerEvidence': paths[0].name, 'writerLatency': writer['submissionLatency'],
              'writerWallSeconds': writer['writerWallSeconds'], 'resources': writer['resources']['combinedUsage'],
              'startedAt': value['startedAt'], 'finishedAt': value['finishedAt'], 'sampleCount': len(samples),
              'processCpuSeconds': process, 'capturedJitCpuSeconds': jit, 'capturedJitSharePercent': jit / process * 100,
              'capturedTopThreadCpuSeconds': dict(thread_cpu.most_common()), 'windows': windows,
              'writerAndVerificationEnvelopeProcessCpuSeconds': sum(s['processCpuNanos'] for s in writer_rows) / 1e9,
              'qsoOperations': {'queue': queue, 'active': active,
                                'aggregateQueueSharePercent': queue['totalSeconds'] / (queue['totalSeconds'] + active['totalSeconds']) * 100},
              'gcFirstToLastSample': [{'name': g['name'], 'countDelta': g['count'] - first_gc[g['name']]['count'],
                                      'collectionMillisDelta': g['millis'] - first_gc[g['name']]['millis']} for g in samples[-1]['gc']],
              'observedApplicationFrames': dict(frames.most_common(20)),
              'limitations': ['Diagnostic clone and test-only package; not ordinary-package performance acceptance.',
                              'Queue timings include QSO listing and creation; no request-level correlation ID is recorded.',
                              'Active time includes asynchronous database/other waits and is not CPU time.',
                              'Only top eight threads per interval; a stack snapshot cannot locate CPU spent earlier in that interval.',
                              'No reproduction of the original 10000-tier import slowdown or proof of its exact cause.',
                              'The 180-second sample includes verification and idle time after the five-writer workload.']}
    path = ROOT / 'docs/delivery/evidence' / ('m7-02-hotspot-probe-' + p['runId'] + '.json')
    assert not path.exists(), 'preserve diagnostic evidence'
    path.write_text(json.dumps(output, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(json.dumps({'samples': len(samples), 'jitPercent': output['capturedJitSharePercent'],
                      'queue': output['qsoOperations'], 'resources': output['resources']}, ensure_ascii=False))


if __name__ == '__main__':
    main()
