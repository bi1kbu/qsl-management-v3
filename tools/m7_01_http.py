"""Current acceptance assertions on fresh objects in the guarded 8092 copy.

Credentials and HTTP bodies stay in .dev; exported evidence contains assertions.
No existing account, role, instance or source-server object is changed.
"""

from datetime import datetime, timezone
import secrets
import uuid

from m0_smoke import API, CONSOLE, ROOT, request
from m6_05_lifecycle import target
from m6_05_recovery import TARGET, actors, write


def key():
    return str(uuid.uuid4())


class Acceptance:
    def __init__(self):
        target()
        self.stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
        self.folder = ROOT / '.dev/m7-01' / ('http-' + self.stamp)
        self.folder.mkdir(parents=True, exist_ok=False)
        self.admin, _ = actors()
        self.data = {'base': TARGET, 'users': {}, 'instances': [], 'resources': {}}
        self.checks, self.trace = [], []

    def save(self):
        write(self.folder / 'fixture.json', self.data)
        write(self.folder / 'http.json', self.trace)

    def check(self, passed, title, ac):
        self.checks.append({'name': title, 'ac': ac, 'passed': bool(passed)})
        print(('PASS ' if passed else 'FAIL ') + title, flush=True)
        if not passed:
            raise AssertionError(title)

    def call(self, method, path, body=None, user=None, expect=(200,), title='HTTP', ac=()):
        status, value = request(method, path, body, user or self.admin, base=TARGET)
        self.trace.append({'method': method, 'path': path, 'status': status,
                           'request': body, 'response': value})
        self.save()
        self.check(status in expect, title + ' [HTTP ' + str(status) + ']', list(ac))
        return value

    def provision(self):
        suffix = secrets.token_hex(4)
        for label, role in [('owner', 'qsl-management-callsign-admin'),
                            ('operator', 'qsl-management-operator'),
                            ('reader', 'qsl-management-operator')]:
            user = {'name': 'm701-' + label + '-' + suffix, 'password': 'M701!' + secrets.token_hex(16)}
            self.data['users'][label] = user
            self.save()
            self.call('POST', CONSOLE + '/users', {**user, 'displayName': user['name'],
                'email': user['name'] + '@example.invalid', 'roles': [role]}, expect=(200, 201),
                title='建立独立验收账号：' + label)
        self.owner = self.data['users']['owner']
        self.operator = self.data['users']['operator']
        self.reader = self.data['users']['reader']
        for _ in range(2):
            body = {'requestId': key(), 'callsign': 'BI1M701'}
            instance = self.call('POST', API + '/instances', body, self.owner, (201,),
                                 '创建同名独立实例', ['AC-01', 'AC-14'])
            self.data['instances'].append(instance)
            again = self.call('POST', API + '/instances', body, self.owner, (201,),
                              '重复创建请求返回原实例', ['AC-03'])
            self.check(again['callsignId'] == instance['callsignId']
                       and again['defaultActivity'] == instance['defaultActivity'],
                       '实例重试不重复创建默认活动', ['AC-03'])
        a, b = self.data['instances']
        self.base = API + '/instances/' + a['callsignId']
        self.other = API + '/instances/' + b['callsignId']
        self.check(a['callsignId'] != b['callsignId'], '同名实例有不同固定ID', ['AC-01', 'AC-14'])
        for label, user in [('operator', self.operator), ('reader', self.reader)]:
            self.call('GET', self.base, user=user, expect=(403,), title='无授权不能读取实例：' + label,
                      ac=['AC-14', 'AC-15'])
            grant = self.call('POST', self.base + '/grants', {'requestId': key(), 'username': user['name'],
                'p01': 'READ', 'p02': 'READ', 'p03': 'READ'}, self.owner, (201,),
                '建立只读共享：' + label, ['AC-14'])
            self.data[label + 'Grant'] = grant
        self.save()

    def grant(self, **levels):
        grant = self.data['operatorGrant']
        body = {k: grant[k] for k in ('version', 'active', 'p01', 'p02', 'p03')}
        self.data['operatorGrant'] = self.call('PUT', self.base + '/grants/' + grant['grantId'],
            {**body, **levels}, self.owner, title='调整专属验收共享权限', ac=['AC-15', 'AC-16'])
        self.save()

    @staticmethod
    def qso_body(qso, **changes):
        names = ('version qsoDate timeOn stationCallsign call mode band freq myCity myGridsquare qth '
                 'address gridsquare callSubject myRig myAntenna myFeedline txPwr rig antenna feedline '
                 'rxPwr details').split()
        return {**{name: qso.get(name) for name in names}, **changes}

    def business(self):
        qbody = {'requestId': key(), 'qsoDate': '2026-11-01', 'timeOn': '01:23:45',
            'stationCallsign': 'BI1M701/P', 'call': 'BG1M701/P', 'mode': 'SSB', 'band': '20m',
            'myCity': '北京', 'qth': '天津', 'txPwr': '50',
            'details': {'rstSent': '59', 'rstRcvd': '57', 'comment': 'M7中文原文'}}
        qso = self.call('POST', self.base + '/qsos', qbody, self.owner, (201,),
                        '创建带完整呼号后缀及中文的QSO', ['AC-01', 'AC-18'])
        self.data['resources']['qso'] = qso
        qpath = self.base + '/qsos/' + qso['qsoId']
        self.check(qso['stationCallsign'] == qbody['stationCallsign'] and qso['call'] == qbody['call']
                   and qso['callSubject'] == 'BG1M701', '完整呼号保留，主体独立识别', ['AC-01'])
        self.check(qso['activityId'] == self.data['instances'][0]['defaultActivity']['activityId'],
                   '正常录入归属唯一默认活动', ['AC-03'])
        self.call('GET', self.other + '/qsos/' + qso['qsoId'], user=self.owner, expect=(403, 404),
                  title='同时管理两个实例也不能跨实例读取QSO', ac=['AC-01', 'AC-27'])
        self.call('PUT', self.other + '/qsos/' + qso['qsoId'], self.qso_body(qso), self.owner,
                  (403, 404), '跨实例路径不能迁移QSO', ['AC-27'])
        for user in (self.operator, self.reader):
            self.call('GET', qpath, user=user, title='共享只读可查看QSO', ac=['AC-15', 'AC-16'])
            self.call('PUT', qpath, self.qso_body(qso, txPwr='100'), user, (403,),
                      '共享只读不能修改QSO', ['AC-15'])
            self.call('GET', self.base + '/audit?from=2026-11-01&to=2026-11-01', user=user,
                      expect=(403,), title='共享用户不能读取实例审计', ac=['AC-23'])
            self.call('GET', self.base + '/grants', user=user, expect=(403,),
                      title='共享用户不能管理授权', ac=['AC-14'])
        self.grant(p03='OPERATE')
        design = self.call('POST', self.base + '/carddesigns', {'requestId': key(), 'name': 'M701验收卡款',
            'purpose': 'QSL', 'qsoCapacity': 2, 'enabled': True}, self.operator, (201,),
            'P03操作维护卡款，不要求P02操作', ['AC-16'])
        batch = self.call('POST', self.base + '/cardbatches', {'requestId': key(),
            'cardDesignId': design['cardDesignId'], 'name': 'M701验收批次',
            'totalQuantity': 200, 'initialAvailable': 180}, self.operator, (201,),
            'P03操作维护批次和初始可用量', ['AC-05', 'AC-12', 'AC-16'])
        cbody = {'requestId': key(), 'batchId': batch['batchId'], 'qsoIds': [qso['qsoId']]}
        card = self.call('POST', self.base + '/cards', cbody, self.operator, (201,),
                         'P03操作使用只读QSO创建独立卡片', ['AC-16', 'AC-17'])
        cpath = self.base + '/cards/' + card['cardId']
        self.data['resources'].update({'design': design, 'batch': batch, 'card': card})
        self.check(card['qsoSnapshots'][0]['txPwr'] == '50', '卡面保存创建时功率', ['AC-17', 'AC-20'])
        self.grant(p02='OPERATE')
        edited = self.call('PUT', qpath, self.qso_body(qso, txPwr='100'), self.operator,
                           title='P02操作更正他人创建的QSO', ac=['AC-15', 'AC-17'])
        self.check(edited['createdBy'] == self.owner['name'] and edited['updatedBy'] == self.operator['name']
                   and edited['txPwr'] == '100', '更正保留创建人并记录本次操作者', ['AC-15', 'AC-17'])
        old_card = self.call('GET', cpath, user=self.reader, title='只读查看旧卡', ac=['AC-17'])
        self.check(old_card['qsoSnapshots'] == card['qsoSnapshots'], 'QSO更正不回写旧卡', ['AC-17', 'AC-20'])
        retry = self.call('POST', self.base + '/qsos', qbody, self.owner, (201,),
                          '更正后重放原创建请求', ['AC-17'])
        self.check(retry['qsoId'] == qso['qsoId'] and retry['txPwr'] == '100',
                   '创建重试返回当前内容，不覆盖更正', ['AC-17'])
        self.call('POST', qpath + '/soft-delete', {'version': edited['version']}, self.operator,
                  (403,), 'P02操作不能软删除QSO', ['AC-15'])
        self.call('POST', cpath + '/soft-delete', {'version': card['version']}, self.operator,
                  (403,), 'P03操作不能软删除卡片', ['AC-16', 'AC-21'])
        made = self.call('POST', cpath + '/complete', {'version': card['version'], 'method': 'HANDWRITTEN'},
                         self.operator, title='人工确认完成制卡', ac=['AC-07', 'AC-20'])
        self.call('POST', cpath + '/release', {'version': made['version']}, self.operator,
                  (409,), '已制作实物不能释放恢复空白库存', ['AC-05', 'AC-07', 'AC-21'])
        self.call('POST', cpath + '/return-to-production', {'version': made['version'], 'requestId': key()},
                  self.operator, (403, 404), '旧退回制卡入口不可调用', ['AC-07'])
        self.grant(p02='MANAGE', p03='MANAGE')
        hidden = self.call('POST', cpath + '/soft-delete', {'version': made['version']}, self.operator,
                           title='P03管理软删除已制卡', ac=['AC-16', 'AC-21'])
        self.check(hidden['deleted'] and not hidden['released'] and hidden['currentQsoIds'] == [qso['qsoId']],
                   '软删除保留耗用及当前QSO占用', ['AC-05', 'AC-21'])
        self.call('GET', cpath, user=self.reader, expect=(403,), title='只读不能查看隐藏卡', ac=['AC-21'])
        self.call('GET', cpath, user=self.operator, title='P03管理可查看隐藏卡', ac=['AC-21'])
        deleted = self.call('POST', qpath + '/soft-delete', {'version': edited['version']}, self.operator,
                            title='P02管理软删除QSO', ac=['AC-15', 'AC-21'])
        remaining = self.call('GET', cpath, user=self.operator, title='源QSO删除后仍可读取卡片', ac=['AC-21'])
        self.check(deleted['deleted'] and remaining['qsoSnapshots'] == card['qsoSnapshots'],
                   '源QSO软删除不级联修改卡片内容', ['AC-17', 'AC-21'])
        self.data['resources'].update({'qso': deleted, 'card': remaining})
        self.save()

    def run(self):
        passed = False
        error_type = None
        try:
            self.provision()
            self.business()
            passed = True
        except Exception as error:
            error_type = type(error).__name__
            raise
        finally:
            self.save()
            write(ROOT / 'docs/delivery/evidence' / ('m7-01-http-' + self.stamp + '.json'),
                  {'base': TARGET, 'passed': passed, 'errorType': error_type, 'checks': self.checks})


if __name__ == '__main__':
    Acceptance().run()
