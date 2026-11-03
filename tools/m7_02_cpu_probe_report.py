"""Summarize bounded JVM samples without treating asynchronous stacks as exact CPU attribution."""

from collections import Counter
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PRIVATE = ROOT / '.dev/m7-02-mysql-cpu'


def main():
    paths = list(PRIVATE.glob('cpu-*/result.json'))
    assert len(paths) == 1
    path = paths[0]
    value = json.loads(path.read_text(encoding='utf-8'))
    checks = json.loads(path.with_name('checks.json').read_text(encoding='utf-8'))
    assert value['state'] == 'COMPLETED' and all(checks['checks'].values())
    samples = value['samples']
    assert all(row['elapsedSeconds'] < 180 for row in samples)
    process = sum(row['processCpuNanos'] for row in samples) / 1e9
    threads, frames = Counter(), Counter()
    windows = []
    for lower, upper in ((0, 60), (60, 120), (120, 180)):
        rows = [r for r in samples if lower <= r['elapsedSeconds'] < upper]
        windows.append({'fromSeconds': lower, 'toSeconds': upper, 'samples': len(rows),
                        'processCpuSeconds': sum(r['processCpuNanos'] for r in rows) / 1e9,
                        'capturedJitThreadCpuSeconds': sum(t['cpuNanos'] for r in rows for t in r['topThreads']
                                                          if t['name'].startswith('JIT Compilation Thread')) / 1e9})
    for row in samples:
        for thread in row['topThreads']:
            threads[thread['name']] += thread['cpuNanos'] / 1e9
            frames.update(set(frame for frame in thread['stack'] if frame.startswith(('run.halo.', 'com.bi1kbu.'))))
    first_gc = {g['name']: g for g in samples[0]['gc']}
    gc = [{'name': g['name'], 'countDelta': g['count'] - first_gc[g['name']]['count'],
           'collectionMillisDelta': g['millis'] - first_gc[g['name']]['millis']} for g in samples[-1]['gc']]
    result = {'runId': checks['runId'], 'diagnosticOnly': True, 'passed': True, 'checks': checks['checks'],
              'rawSha256': hashlib.sha256(path.read_bytes()).hexdigest(), 'startedAt': value['startedAt'],
              'finishedAt': value['finishedAt'], 'maximumWindowSeconds': 180, 'sampleCount': len(samples),
              'lastSampleElapsedSeconds': samples[-1]['elapsedSeconds'], 'processCpuSeconds': process,
              'capturedTopThreadCpuSeconds': dict(threads.most_common()), 'windows': windows,
              'capturedJitShareOfProcessCpuPercent': 100 * sum(v for k,v in threads.items() if k.startswith('JIT Compilation Thread')) / process,
              'gcCountersFirstToLastSample': gc,
              'compilationMillisFirstToLastSample': samples[-1]['compilationMillis'] - samples[0]['compilationMillis'],
              'observedApplicationFrames': dict(frames.most_common(20)),
              'limitations': ['Test-only plugin; timings are not ordinary-package acceptance.',
                              'Only top eight Java threads per interval; captured CPU is a lower bound per named thread.',
                              'Stack snapshot is taken after the CPU interval, not where that CPU time was necessarily spent.',
                              'GC and compilation elapsed counters are not CPU times; first-to-last deltas omit first interval.',
                              'The window covers upload/start/preparation, not the entire import or long-term load.']}
    output = ROOT / 'docs/delivery/evidence' / ('m7-02-cpu-probe-' + checks['runId'] + '.json')
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print('PASS bounded sampling summary:', len(samples), 'samples; captured JIT share', round(result['capturedJitShareOfProcessCpuPercent'], 2))


if __name__ == '__main__':
    main()
