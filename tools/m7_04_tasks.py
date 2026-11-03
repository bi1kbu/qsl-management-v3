"""Prepare preserved task recovery fixtures on the guarded M7-04 source only."""
import argparse
from datetime import datetime, timezone
from urllib.parse import urlencode

import m7_04_env as env


def seed():
    name, profile, _ = env.active()
    assert name == 'source' and profile['version'] == env.PROBE_VERSION
    directory = env.directory(name) / 'tasks'
    directory.mkdir(exist_ok=True)
    users = env.read(env.directory(name) / 'credentials.json')
    admin = env.client_for(name)
    routes = {
        'import': ('/apis/console.api.qslm3importprobe.halo.run/v1alpha1/prepare-backup',
                   {'owner': users['owner']['name'], 'operator': users['operator']['name']}),
        'fill': ('/apis/console.api.qslm3fillprobe.halo.run/v1alpha1/prepare-backup',
                 {'owner': users['owner']['name']}),
        'build': ('/apis/console.api.qslm4buildprobe.halo.run/v1alpha1/prepare-backup', {}),
    }
    for kind, (path, params) in routes.items():
        saved = directory / (kind + '.json')
        started = directory / (kind + '-started.json')
        if saved.exists():
            result = env.read(saved)
            assert result['passed'], 'prior fixture failed; inspect saved evidence before retry'
            continue
        assert not started.exists(), 'fixture outcome unknown; inspect current source before retry'
        env.write(started, {'runId': profile['runId'], 'at': datetime.now(timezone.utc).isoformat()})
        if params:
            path += '?' + urlencode(params)
        status, result = admin.raw('POST', path, timeout=240)
        env.write(saved, result)
        assert status == 200 and result['passed'], 'fixture failed; full result is saved privately'
        print('PASS prepared unfinished ' + kind + ' fixture', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['seed'])
    parser.parse_args()
    seed()
