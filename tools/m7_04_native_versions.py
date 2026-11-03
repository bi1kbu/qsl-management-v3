"""Observe and reproduce version-reset effects on the isolated native profile.

observe performs ordinary GETs and reads existing local native archives only.
run-repro requires one explicit case and never changes source/target profiles.
Results describe actual responses; a completed experiment is not a correctness
claim. Unknown write outcomes require inspection and are never resent.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import time
import uuid

import m7_04_env as env
import m7_04_native_backup as native
from m7_04_task_verify import fixtures, task_path

ROOT = env.directory('native')
JOURNAL = ROOT / 'native-version-repro.json'
RESTORE = ROOT / 'native-restore-unfinished-tasks.json'
BASELINE_ARCHIVE = ROOT / 'native-snapshots/after-unfinished-tasks/backup.zip'
STOCK_VERSION_REVIEW = '卡款或批次已变化，请核对当前图片、容量和库存'


def now():
    return datetime.now(timezone.utc).isoformat()


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def receipt(qso, command):
    return [value for value in qso.get('mutationReceipts', []) if value['commandId'] == command]


def build_stock_blocker(task, batch_id, required_capacity):
    stock = task.get('currentStock')
    if not isinstance(stock, dict) or not isinstance(stock.get('design'), dict) or not isinstance(stock.get('batch'), dict):
        return 'current stock unavailable'
    if task.get('stockIssue') not in (None, '', STOCK_VERSION_REVIEW):
        return 'unrecognized stock issue'
    if task.get('auditPending') is not False:
        return 'task audit pending or unknown'
    design, batch = stock['design'], stock['batch']
    if batch.get('batchId') != batch_id or not design.get('cardDesignId') or batch.get('cardDesignId') != design['cardDesignId']:
        return 'stock identity mismatch'
    for value in (design, batch):
        if value.get('enabled') is not True or value.get('deleted') is not False or value.get('auditPending') is not False:
            return 'stock disabled, deleted, audit pending or unknown'
        if type(value.get('version')) is not int or value['version'] < 0:
            return 'stock version unavailable'
    if batch.get('anomaly') is not False or type(batch.get('available')) is not int or batch['available'] <= 0:
        return 'stock anomalous or unavailable'
    if design.get('purpose') not in ('QSL', 'BOTH'):
        return 'stock purpose cannot build QSL cards'
    if type(design.get('qsoCapacity')) is not int or design['qsoCapacity'] < required_capacity:
        return 'stock capacity insufficient or unknown'
    return None


class Experiment:
    def __init__(self):
        name, self.profile, _ = env.active()
        assert name == 'native' and self.profile['artifactKind'] == 'ordinary'
        restored = env.read(RESTORE)
        assert restored['state'] == 'VERIFIED' and restored['runId'] == self.profile['runId']
        manifest, source_path = native.bound_backup('unfinished-tasks')
        assert restored['zipSha256'] == manifest['zipSha256']
        self.source = native.parse_archive(source_path)
        baseline_manifest = env.read(BASELINE_ARCHIVE.parent / 'manifest.json')
        assert baseline_manifest['state'] == 'SUCCEEDED'
        assert baseline_manifest['sourceProfile'] == 'native'
        assert baseline_manifest['sourceRunId'] == self.profile['runId']
        assert native.sha256(BASELINE_ARCHIVE) == baseline_manifest['zipSha256']
        self.baseline = native.parse_archive(BASELINE_ARCHIVE)
        self.fixtures = fixtures()
        self.scopes = {env.API + '/instances/' + self.fixtures[kind]['callsignId'] for kind in ('merge', 'build')}
        self.client = env.client_for('native')
        if JOURNAL.exists():
            self.saved = env.read(JOURNAL)
            assert self.saved['runId'] == self.profile['runId'] and self.saved['restoreSha256'] == digest(RESTORE)
            assert self.saved['sourceArchiveSha256'] == manifest['zipSha256']
        else:
            self.saved = {'runId': self.profile['runId'], 'restoreSha256': digest(RESTORE),
                          'sourceArchiveSha256': manifest['zipSha256'],
                          'nativeBaselineArchiveSha256': baseline_manifest['zipSha256'],
                          'createdAt': now(), 'steps': {}, 'observations': [], 'cases': {}}
            self.save()

    def save(self):
        temporary = JOURNAL.with_suffix('.json.tmp')
        env.write(temporary, self.saved)
        temporary.replace(JOURNAL)

    def guard(self, path, mutate=False):
        assert any(path.startswith(scope + '/') for scope in self.scopes), 'outside known recovery fixtures'
        if mutate:
            name, profile, _ = env.active()
            assert name == 'native' and profile['runId'] == self.saved['runId']
            assert profile['artifactKind'] == 'ordinary'
            assert digest(RESTORE) == self.saved['restoreSha256']

    def read(self, label, path):
        self.guard(path)
        status, value = self.client.raw('GET', path)
        result = {'status': status, 'value': value}
        self.saved['observations'].append({'label': label, 'path': path, 'at': now(), **result})
        self.save()
        return result

    def once(self, label, method, path, body=None, request_id=False):
        steps = self.saved['steps']
        if label not in steps:
            step_id = str(uuid.uuid4())
            command = dict(body) if body is not None else None
            if request_id:
                command['requestId'] = step_id
            steps[label] = {'stepId': step_id, 'method': method, 'path': path,
                            'body': command, 'createdAt': now()}
            self.save()
        step = steps[label]
        comparison = dict(step['body']) if step['body'] is not None else None
        if request_id:
            assert comparison.pop('requestId') == step['stepId']
        assert (method, path, body) == (step['method'], step['path'], comparison), 'stored request changed'
        if 'status' not in step:
            assert method == 'GET' or not step.get('sent'), 'write outcome unknown; inspect before retry'
            self.guard(path, mutate=method != 'GET')
            step['sent'] = True
            self.save()
            status, value = self.client.raw(method, path, step['body'])
            step.update(status=status, value=value, finishedAt=now())
            self.save()
        return {'status': step['status'], 'value': step['value']}

    def source_sample(self, sample):
        source_qso = self.source[('Qso', sample['targetId'])]
        source_entry = self.source[('ImportEntry', sample['entryId'])]
        baseline_qso = self.baseline[('Qso', sample['targetId'])]
        baseline_entry = self.baseline[('ImportEntry', sample['entryId'])]
        decision = source_entry['decision']
        assert decision['targetVersion'] == sample['frozenTargetVersion']
        assert decision['commandId'] == sample['commandId']
        return {'scenario': sample['scenario'], 'sourceObjectVersion': source_qso['metadata']['version'],
                'frozenTargetVersion': decision['targetVersion'], 'frozenDecision': decision,
                'sourceQth': source_qso['spec']['fields'].get('qth'),
                'sourceReceipts': receipt(source_qso, sample['commandId']),
                'nativeBaselineVersion': baseline_qso['metadata']['version'],
                'nativeBaselineReceipts': receipt(baseline_qso, sample['commandId']),
                'nativeBaselineDecision': baseline_entry.get('decision'),
                'nativeBaselineDecisionPreserved': baseline_entry.get('decision') == decision,
                'baselineBusinessFieldsEqual': source_qso['spec']['fields'] == baseline_qso['spec']['fields'],
                'receiptScope': 'existing archive captured immediately after native restore; not a new live raw read'}

    def qso_path(self, kind, qso_id):
        return env.API + '/instances/' + self.fixtures[kind]['callsignId'] + '/qsos/' + qso_id

    def review_path(self, sample):
        return task_path('merge', self.fixtures['merge']) + '/entries/' + str(sample['number']) + '/review'

    def observe(self):
        report = {'capturedAt': now(), 'runId': self.profile['runId'], 'merge': [], 'build': {}}
        for sample in self.fixtures['merge']['samples']:
            row = self.source_sample(sample)
            row['currentQso'] = self.read('observe-merge-qso-' + str(sample['number']), self.qso_path('merge', sample['targetId']))
            row['currentReview'] = self.read('observe-merge-review-' + str(sample['number']), self.review_path(sample))
            if row['currentQso']['status'] == 200:
                current = row['currentQso']['value']
                row['currentVersionEqualsFrozen'] = current['version'] == row['frozenTargetVersion']
                row['baselineArchiveVersionEqualsCurrent'] = current['version'] == row['nativeBaselineVersion']
            report['merge'].append(row)
        fixture = self.fixtures['build']
        task = self.source[('CardBuildTask', fixture['taskId'])]
        report['build']['sourcePlan'] = task['spec']['plan']
        report['build']['nativeBaselinePlan'] = self.baseline[('CardBuildTask', fixture['taskId'])]['spec']['plan']
        report['build']['currentTask'] = self.read('observe-build-task', task_path('build', fixture))
        report['build']['currentItems'] = self.read('observe-build-items', task_path('build', fixture) + '/items?page=1&size=20')
        report['build']['qsos'] = []
        for planned in task['spec']['plan']:
            hint = planned['qsos'][0]
            source_qso = self.source[('Qso', hint['qsoId'])]
            baseline_qso = self.baseline[('Qso', hint['qsoId'])]
            report['build']['qsos'].append({'number': planned['number'], 'frozenVersion': hint['version'],
                'sourceVersion': source_qso['metadata']['version'],
                'nativeBaselineVersion': baseline_qso['metadata']['version'],
                'baselineBusinessFieldsEqual': source_qso['spec']['fields'] == baseline_qso['spec']['fields'],
                'current': self.read('observe-build-qso-' + str(planned['number']), self.qso_path('build', hint['qsoId']))})
        self.saved['latestObservation'] = report
        self.save()
        return report

    def run_merge(self, stale):
        case = 'merge-stale' if stale else 'merge-unchanged'
        if case in self.saved['cases']:
            return self.saved['cases'][case]
        sample = next(row for row in self.fixtures['merge']['samples'] if row['scenario'] == (
            'uncommitted-stale' if stale else 'uncommitted-unchanged'))
        qso_path, review_path = self.qso_path('merge', sample['targetId']), self.review_path(sample)
        before_qso = self.once(case + '-before-qso', 'GET', qso_path)
        before_review = self.once(case + '-before-review', 'GET', review_path)
        result = {'case': case, 'source': self.source_sample(sample),
                  'beforeQso': before_qso, 'beforeReview': before_review}
        if before_qso['status'] != 200 or before_review['status'] != 200:
            return self.finish(case, result, 'NOT_RUN_REQUIRED_READ_FAILED')
        if not before_review['value']['decisionPending']:
            return self.finish(case, result, 'NOT_RUN_ORIGINAL_DECISION_ALREADY_FINISHED')
        current = before_qso['value']
        frozen = sample['frozenTargetVersion']
        result['beforeVersionEqualsFrozen'] = current['version'] == frozen
        if stale:
            if current['qth'] != sample['expectedQthAfterResume']:
                return self.finish(case, result, 'NOT_RUN_MANUAL_QTH_ALREADY_CHANGED')
            if current['version'] != frozen:
                # Exactly one ordinary activity change: update + audit-clear update.
                # No QSO edit, raw Extension write, version assignment or unbounded loop.
                if current['version'] + 2 != frozen or current['auditPending'] or current['referencePending']:
                    return self.finish(case, result, 'NOT_RUN_NO_BOUNDED_ACTIVITY_PATH_TO_FROZEN_VERSION')
                scope = env.API + '/instances/' + self.fixtures['merge']['callsignId']
                activity = self.once(case + '-create-activity', 'POST', scope + '/activities',
                    {'name': 'M7-04原生恢复版本复现活动', 'description': '仅native副本：保持QTH并观察两次真实QSO写入'}, request_id=True)
                result['activityCreation'] = activity
                if activity['status'] != 201:
                    return self.finish(case, result, 'NOT_RUN_ACTIVITY_CREATION_REJECTED')
                moved = self.once(case + '-change-activity', 'POST', qso_path + '/change-activity',
                                  {'version': current['version'], 'activityId': activity['value']['id']})
                result['activityChange'] = moved
                if moved['status'] != 200:
                    return self.finish(case, result, 'NOT_RUN_ACTIVITY_CHANGE_REJECTED')
                current = moved['value']
                result['actualVersionIncrease'] = current['version'] - before_qso['value']['version']
                if current['qth'] != before_qso['value']['qth'] or current['version'] != frozen:
                    return self.finish(case, result, 'NOT_RUN_ACTIVITY_DID_NOT_REACH_EXACT_COLLISION_WITH_QTH_PRESERVED')
            result['collisionReached'] = current['version'] == frozen
            result['collisionNote'] = 'Empty frozen fieldChoices may still protect the later manual QTH independently of version checks.'
        result['continued'] = self.once(case + '-continue', 'POST', review_path.removesuffix('/review') + '/continue',
                                       {'version': before_review['value']['version']})
        result['afterQso'] = self.once(case + '-after-qso', 'GET', qso_path)
        result['afterReview'] = self.once(case + '-after-review', 'GET', review_path)
        if result['afterQso']['status'] == 200:
            after = result['afterQso']['value']
            result['qthPreserved'] = after['qth'] == current['qth']
            result['qthBeforeContinuation'] = current['qth']
            result['qthAfterContinuation'] = after['qth']
            result['qsoVersionBeforeContinuation'] = current['version']
            result['qsoVersionAfterContinuation'] = after['version']
        if result['afterReview']['status'] == 200:
            result['finalEntryState'] = result['afterReview']['value']['state']
            result['decisionStillPending'] = result['afterReview']['value']['decisionPending']
        return self.finish(case, result, 'RECORDED_ACTUAL_RESPONSE')

    def run_build(self):
        case = 'build'
        if case in self.saved['cases']:
            previous = self.saved['cases'][case]
            prior_steps = {label: step for label, step in self.saved['steps'].items() if label.startswith('build-')}
            if (previous['experimentStatus'] != 'NOT_RUN_CURRENT_STOCK_UNAVAILABLE'
                    or any(step['method'] != 'GET' for step in prior_steps.values())):
                return previous
            # Keep the rejected preflight and its exact reads. A retry must observe
            # current stock afresh and must never discard an attempted write.
            self.saved.setdefault('caseHistory', {}).setdefault(case, []).append(
                {'result': previous, 'steps': prior_steps, 'retryAt': now()})
            del self.saved['cases'][case]
            for label in prior_steps:
                del self.saved['steps'][label]
            self.save()
        fixture = self.fixtures['build']
        path = task_path('build', fixture)
        before = self.once('build-before-task', 'GET', path)
        items = self.once('build-before-items', 'GET', path + '/items?page=1&size=20')
        second = self.once('build-before-second-qso', 'GET', self.qso_path('build', fixture['evidence']['secondQsoId']))
        result = {'case': case, 'beforeTask': before, 'beforeItems': items, 'secondQso': second,
                  'secondFrozenVersion': fixture['evidence']['secondFrozenVersion'],
                  'secondSourceVersion': fixture['evidence']['secondCurrentVersion']}
        if before['status'] != 200 or items['status'] != 200 or second['status'] != 200:
            return self.finish(case, result, 'NOT_RUN_REQUIRED_READ_FAILED')
        source_task = self.source[('CardBuildTask', fixture['taskId'])]
        planned = next(row for row in source_task['spec']['plan'] if row['number'] == 2)
        source_qso = self.source[('Qso', fixture['evidence']['secondQsoId'])]
        baseline_qso = self.baseline[('Qso', fixture['evidence']['secondQsoId'])]
        result['versionResetOnlyEvidence'] = (
            planned['qsos'][0]['version'] == source_qso['metadata']['version']
            and source_qso['spec']['fields'] == baseline_qso['spec']['fields']
            and second['value']['version'] == baseline_qso['metadata']['version']
            and source_qso['metadata']['version'] != baseline_qso['metadata']['version'])
        task = before['value']
        if task['state'] in ('COMPLETED', 'DRAFT', 'RUNNING'):
            return self.finish(case, result, 'NOT_RUN_TASK_NOT_PAUSED')
        stock = task.get('currentStock')
        ready_numbers = {item['number'] for item in items['value']['items'] if item['state'] == 'READY'}
        required_capacity = max((len(row['qsos']) for row in source_task['spec']['plan']
                                 if row['number'] in ready_numbers), default=1)
        result['stockBlocker'] = build_stock_blocker(task, fixture['batchId'], required_capacity)
        if result['stockBlocker']:
            return self.finish(case, result, 'NOT_RUN_CURRENT_STOCK_UNAVAILABLE')
        result['stockVersionReviewAcknowledged'] = task.get('stockIssue') == STOCK_VERSION_REVIEW
        result['continued'] = self.once('build-continue', 'POST', path + '/continue',
            {'version': task['version'], 'designVersion': stock['design']['version'], 'batchVersion': stock['batch']['version']})
        if result['continued']['status'] == 200:
            deadline = time.monotonic() + 120
            while True:
                current = self.read('build-poll', path)
                result['afterTask'] = current
                if current['status'] != 200 or current['value']['state'] != 'RUNNING' or time.monotonic() >= deadline:
                    break
                time.sleep(.5)
        result['afterItems'] = self.read('build-after-items', path + '/items?page=1&size=20')
        result['afterSecondQso'] = self.read('build-after-second-qso', self.qso_path('build', fixture['evidence']['secondQsoId']))
        scope = env.API + '/instances/' + fixture['callsignId']
        result['afterStock'] = self.read('build-after-stock', scope + '/cardbatches/' + fixture['batchId'])
        if result['afterItems']['status'] == 200:
            row = next((item for item in result['afterItems']['value']['items'] if item['number'] == 2), None)
            result['unchangedSecondPlanResult'] = row
            result['secondPlanSkipped'] = row is not None and row['state'] == 'SKIPPED'
            result['unchangedSecondPlanSkipped'] = (result['secondPlanSkipped'] and result['versionResetOnlyEvidence']
                and result['afterSecondQso'] == second)
        return self.finish(case, result, 'RECORDED_ACTUAL_RESPONSE')

    def finish(self, case, result, status):
        result.update(experimentStatus=status, finishedAt=now())
        self.saved['cases'][case] = result
        self.save()
        return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=('observe', 'run-repro'))
    parser.add_argument('--case', choices=('merge-unchanged', 'merge-stale', 'build'))
    args = parser.parse_args()
    if (args.mode == 'run-repro') != bool(args.case):
        parser.error('run-repro requires exactly one --case; observe accepts none')
    experiment = Experiment()
    try:
        if args.mode == 'observe':
            result = experiment.observe()
            print(json.dumps({'observationSaved': True, 'mergeSamples': len(result['merge']),
                              'buildQsos': len(result['build']['qsos'])}), flush=True)
        else:
            result = experiment.run_build() if args.case == 'build' else experiment.run_merge(args.case == 'merge-stale')
            print(json.dumps({key: result[key] for key in ('case', 'experimentStatus', 'collisionReached',
                'qthPreserved', 'finalEntryState', 'unchangedSecondPlanSkipped') if key in result}), flush=True)
    except Exception as error:
        experiment.saved['failure'] = {'at': now(), 'mode': args.mode, 'case': args.case,
                                       'type': type(error).__name__, 'message': str(error)}
        experiment.save()
        print('STOP native version experiment:', type(error).__name__, flush=True)
        raise SystemExit(1) from None


if __name__ == '__main__':
    main()
