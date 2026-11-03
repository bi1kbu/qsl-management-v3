"""Assemble the completed 256/64 comparison from immutable measured evidence."""

from collections import Counter
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
EVIDENCE = ROOT / 'docs/delivery/evidence'
OLD = '20261102t030242z-9e251d95'
NEW = '20261102t073719z-85728568'


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def workloads(run):
    result = {}
    for path in EVIDENCE.glob('m7-02-*.json'):
        data = read(path)
        if data.get('runId') == run and 'resources' in data and ('target' in data or 'scenario' in data):
            result[str(data.get('target', data.get('scenario')))] = (path.name, data)
    assert len(result) == 7
    assert all(d['passed'] and d['resources']['resourceCollectionPassed'] for _, d in result.values())
    return result


def distribution(profile):
    paths = list((ROOT / '.dev' / profile).glob('final-*/mysql-cold/audit.tsv'))
    assert len(paths) == 1
    result = Counter()
    for line in paths[0].read_text(encoding='utf-8').splitlines():
        _, _, hexadecimal = line.split('\t')
        data = json.loads(bytes.fromhex(hexadecimal))
        result.update(event['resource'] + ':' + event['action'] for event in data['spec']['entries'])
    return dict(sorted(result.items()))


def main():
    old, new = workloads(OLD), workloads(NEW)
    comparisons = []
    for key in ('1000', '5000', '10000', 'writers', 'mixed', 'writers-main', 'mixed-main'):
        old_name, a = old[key]
        new_name, b = new[key]
        row = {'scenario': key, 'baselineEvidence': old_name, 'candidateEvidence': new_name,
               'baselineResources': a['resources']['combinedUsage'], 'candidateResources': b['resources']['combinedUsage']}
        if 'target' in b:
            assert a['input'] == b['input']
            row.update(identicalInputBytes=True, baselineImportSeconds=a['confirmToObservedCompleteSeconds'],
                       candidateImportSeconds=b['confirmToObservedCompleteSeconds'],
                       baselineConcurrentRead=a.get('readDuringImport'), candidateConcurrentRead=b.get('readDuringImport'))
        else:
            row.update(baselineSubmission=a['submissionLatency'], candidateSubmission=b['submissionLatency'])
        comparisons.append(row)
    a = read(EVIDENCE / 'm7-02-mysql-binlog-diagnostic-20261102.json')
    b = read(EVIDENCE / f'm7-02-mysql-binlog-{NEW}.json')
    assert a['passed'] and b['passed']
    old_distribution, new_distribution = distribution('m7-02-mysql-1g'), distribution('m7-02-mysql-64')
    assert old_distribution == new_distribution
    summary = {'runId': NEW, 'baselineRunId': OLD, 'comparisonComplete': True, 'm702Accepted': False,
               'cpu75TargetPassed': False, 'workloads': comparisons,
               'concurrentReadSuccesses': sum(d.get('readDuringImport', {}).get('samples', 0) for _, d in new.values()),
               'manualWriteSuccesses': sum(d.get('successfulResponses', 0) for _, d in new.values()),
               'maxSampleMemoryPercent': max(d['resources']['combinedUsage']['memorySampleMaximumPercent'] for _, d in new.values()),
               'maxIntervalCpuPercent': max(d['resources']['combinedUsage']['cpuIntervalMaximumPercent'] for _, d in new.values()),
               'over75CpuIntervals': sum(d['resources']['combinedUsage']['cpuIntervalsAbove75Percent'] for _, d in new.values()),
               'measuredCpuIntervals': sum(d['resources']['combinedUsage']['cpuMeasuredIntervals'] for _, d in new.values()),
               'auditResourceActionDistributionEqual': True, 'coldAuditDistribution': new_distribution,
               'binlog': {'baselineBytes': a['totalBinlogBytes'], 'candidateBytes': b['totalBinlogBytes'],
                          'reductionPercent': 100 * (1 - b['totalBinlogBytes'] / a['totalBinlogBytes']),
                          'baselineAudit': a['extensionKinds']['dailyaudits'], 'candidateAudit': b['extensionKinds']['dailyaudits'],
                          'auditWireReductionPercent': 100 * (1 - b['extensionKinds']['dailyaudits']['wireBytes'] / a['extensionKinds']['dailyaudits']['wireBytes'])},
               'limitations': ['One measured run per version, no fixed latency/SLA claim.',
                               'Read counts differ because five readers use one-second think time until import ends.',
                               '5000 cold audit latency and 10000 concurrent-read P95 regressed; all evidence retained.',
                               'CPU exceeds 75% during preparation, one formal-import interval and first five-writer scenario.',
                               'Further CPU direction and acceptance remain pending user decision.']}
    destination = EVIDENCE / f'm7-02-64-summary-{NEW}.json'
    destination.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print('PASS summary: reads', summary['concurrentReadSuccesses'], 'writes', summary['manualWriteSuccesses'],
          'binlog reduction', summary['binlog']['reductionPercent'], 'audit reduction', summary['binlog']['auditWireReductionPercent'])


if __name__ == '__main__':
    main()
