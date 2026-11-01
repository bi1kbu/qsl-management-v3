"""Rebuild only the explicitly authorized qsl-m0 Halo development instance on 8091."""
import argparse
from contextlib import redirect_stdout
import http.cookiejar
import io
import json
from pathlib import Path
import re
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request

import m0_smoke as native


def docker(*args):
    return subprocess.check_output(['docker', *args], cwd=native.ROOT, text=True, encoding='utf-8')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--rebuild-8091', action='store_true')
    mode.add_argument('--setup-only', action='store_true', help='resume setup after a completed volume rebuild')
    parser.add_argument('--jar', type=Path, required=True)
    args = parser.parse_args()
    assert args.jar.resolve().is_file()
    state = json.loads(native.STATE.read_text(encoding='utf-8'))
    source = json.loads((native.ROOT / '.dev/m2-03-fixture.json').read_text(encoding='utf-8'))
    assert state['base'] == source['base'] == native.BASE == 'http://127.0.0.1:8091'
    config = json.loads(docker('compose', '-f', 'compose.dev.yaml', 'config', '--format', 'json'))
    assert config['name'] == 'qsl-m0' and set(config['services']) == {'halo'}
    assert config['volumes']['halo-data']['name'] == 'qsl-m0_halo-data'
    info = json.loads(docker('inspect', 'qsl-m0-halo'))[0]
    labels = info['Config']['Labels']
    assert labels['com.docker.compose.project'] == 'qsl-m0'
    assert Path(labels['com.docker.compose.project.working_dir']).resolve() == native.ROOT.resolve()
    assert info['HostConfig']['PortBindings'] == {'8090/tcp': [{'HostIp': '127.0.0.1', 'HostPort': '8091'}]}
    assert len(info['Mounts']) == 1 and info['Mounts'][0]['Name'] == 'qsl-m0_halo-data'
    volume = json.loads(docker('volume', 'inspect', 'qsl-m0_halo-data'))[0]
    assert volume['Labels']['com.docker.compose.project'] == 'qsl-m0'
    print('Verified project, container, 8091 binding and exclusive development volume.', flush=True)
    if args.rebuild_8091:
        docker('compose', '-f', 'compose.dev.yaml', 'down', '--volumes')
        docker('compose', '-f', 'compose.dev.yaml', 'up', '-d')
    print('Development volume rebuilt; waiting for Halo setup.', flush=True)
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    deadline = time.monotonic() + 120
    while True:
        try:
            request = urllib.request.Request(native.BASE + '/system/setup', headers={'Accept': 'text/html'})
            with opener.open(request, timeout=10) as response:
                page = response.read().decode('utf-8')
                if response.status == 200:
                    break
        except (urllib.error.URLError, ConnectionError, TimeoutError):
            pass
        if time.monotonic() >= deadline:
            raise RuntimeError('Halo setup did not become ready')
        time.sleep(1)
    admin = state['admin']
    data = {'username': admin['name'], 'password': admin['password'], 'email': admin['name'] + '@example.invalid',
            'siteTitle': 'QSL M6 开发验证', 'language': 'zh-CN', 'externalUrl': 'http://localhost:8091'}
    csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
    if csrf:
        data['_csrf'] = csrf.group(1)
    with redirect_stdout(io.StringIO()):
        native.expect(native.request('POST', '/system/setup', urllib.parse.urlencode(data),
                      content_type='application/x-www-form-urlencoded', opener=opener), [200, 204], 'setup')
    native.save({'base': native.BASE, 'admin': admin})
    native.install({'admin': admin}, args.jar.resolve())
    owner = source['users']['owner']
    with redirect_stdout(io.StringIO()):
        native.expect(native.request('POST', native.CONSOLE + '/users', {
            'name': owner['name'], 'password': owner['password'], 'email': owner['name'] + '@example.invalid',
            'displayName': 'M603 呼号管理员', 'roles': ['qsl-management-callsign-admin']}, admin), [200, 201], 'owner')
    print('Fresh Halo and probe package installed; existing local test credentials retained, old business data removed.', flush=True)


if __name__ == '__main__':
    main()
