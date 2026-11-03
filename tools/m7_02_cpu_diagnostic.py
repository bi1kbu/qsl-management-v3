"""Attribute existing M7-02 MySQL CPU samples to containers and observed import phases."""

import argparse
from collections import defaultdict
from datetime import datetime
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
EVIDENCE = ROOT / 'docs/delivery/evidence'


def main(run_id, workload_count):
    result = {'runId': run_id, 'readOnly': True, 'workloads': [],
              'phaseAlignment': 'approximate: first resource timestamp plus confirm offset; last observed poll at interval midpoint',
              'limits': 'phase boundaries have polling/collection uncertainty; these are container counters, not function profiles'}
    for path in sorted(EVIDENCE.glob('m7-02-*.json')):
        source = json.loads(path.read_text(encoding='utf-8'))
        if source.get('runId') != run_id or not ('target' in source or 'scenario' in source):
            continue
        assert source['passed'] and source['resources']['resourceCollectionPassed']
        samples = source['resources']['samples']
        start = datetime.fromisoformat(samples[0]['at'])
        offset = source.get('totalSeconds', 0) - source.get('confirmToObservedCompleteSeconds', 0)
        phases = defaultdict(lambda: {'seconds': 0, 'haloCpuSeconds': 0, 'mysqlCpuSeconds': 0,
                                     'intervals': 0, 'over75Intervals': 0})
        high = []
        for before, after in zip(samples, samples[1:]):
            a, b = datetime.fromisoformat(before['at']), datetime.fromisoformat(after['at'])
            seconds = (b - a).total_seconds()
            elapsed = (b - start).total_seconds()
            midpoint = elapsed - seconds / 2 - offset
            observed = [p for p in source.get('progress', []) if p['seconds'] <= midpoint]
            phase = observed[-1]['state'] if observed else ('BEFORE_FIRST_POLL' if 'target' in source else source['scenario'])
            cpu = {name: (after['services'][name]['cpuUsageMicroseconds'] - before['services'][name]['cpuUsageMicroseconds']) / 1e6
                   for name in ('halo', 'mysql')}
            assert seconds > 0 and all(value >= 0 for value in cpu.values())
            aggregate = phases[phase]
            aggregate['seconds'] += seconds
            aggregate['haloCpuSeconds'] += cpu['halo']
            aggregate['mysqlCpuSeconds'] += cpu['mysql']
            aggregate['intervals'] += 1
            if sum(cpu.values()) / seconds > 1.5:
                aggregate['over75Intervals'] += 1
                high.append({'fromSeconds': elapsed - seconds, 'toSeconds': elapsed, 'phase': phase,
                             'haloCores': cpu['halo'] / seconds, 'mysqlCores': cpu['mysql'] / seconds})
        for phase in phases.values():
            phase['haloAverageCores'] = phase['haloCpuSeconds'] / phase['seconds']
            phase['mysqlAverageCores'] = phase['mysqlCpuSeconds'] / phase['seconds']
        result['workloads'].append({'evidence': path.name, 'scenario': source.get('scenario', str(source.get('target'))),
                                    'phases': phases, 'above75Intervals': high})
    assert len(result['workloads']) == workload_count
    out = EVIDENCE / f'm7-02-cpu-phases-{run_id}-{workload_count}-workloads.json'
    assert not out.exists(), 'preserve earlier diagnostic result'
    out.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8', newline='\n')
    for row in result['workloads']:
        print(row['scenario'], {name: {k: round(v, 3) for k, v in values.items()
                                      if k in ('seconds', 'haloAverageCores', 'mysqlAverageCores', 'over75Intervals')}
                                for name, values in row['phases'].items()})


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run-id', required=True)
    parser.add_argument('--workloads', type=int, default=7)
    args = parser.parse_args()
    main(args.run_id, args.workloads)
