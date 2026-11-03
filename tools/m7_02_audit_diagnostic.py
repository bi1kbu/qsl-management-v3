"""Use actual Halo/plugin classes against a read-only stopped-environment snapshot."""

from datetime import datetime, timezone
import json
import os
from pathlib import Path
import subprocess

from m7_02_env import IMAGE, JAR, PRIVATE, ROOT, docker, target, write


def run():
    environment, info = target()
    assert not info['State']['Running'], 'stop the business load before diagnostic measurements'
    snapshot = sorted(PRIVATE.glob('stopped-*'))[-1]
    assert (snapshot / 'audit.json').is_file()
    # The pinned Halo image is a JRE. Compile only this diagnostic with the project's
    # locked API dependencies; execution still uses the actual Halo image's libraries.
    cache = Path(os.environ.get('GRADLE_USER_HOME', Path.home() / '.gradle')) / 'caches/modules-2/files-2.1'
    artifacts = {'run.halo.app:api', 'com.fasterxml.jackson.core:jackson-core',
                 'com.fasterxml.jackson.core:jackson-databind', 'com.fasterxml.jackson.core:jackson-annotations'}
    jars = [str(JAR)]
    for line in (ROOT / 'gradle.lockfile').read_text(encoding='utf-8').splitlines():
        coordinate = line.split('=')[0].split(':')
        if len(coordinate) == 3 and ':'.join(coordinate[:2]) in artifacts:
            group, name, version = coordinate
            matches = list((cache / group / name / version).glob('*/' + name + '-' + version + '.jar'))
            assert len(matches) == 1
            jars.append(str(matches[0]))
    assert len(jars) == 5
    classes = PRIVATE / 'diagnostic-classes'
    classes.mkdir(exist_ok=True)
    compiled = subprocess.run(['C:/Program Files/Java/jdk-21/bin/javac.exe',
        '-J-Dfile.encoding=UTF-8', '-J-Dsun.stdout.encoding=UTF-8', '-J-Dsun.stderr.encoding=UTF-8',
        '-J-Duser.language=en', '-J-Duser.country=US', '-encoding', 'UTF-8',
        '--release', '21', '-cp', os.pathsep.join(jars), '-d', str(classes),
        str(ROOT / 'tools/M702AuditDiagnostic.java')], capture_output=True, text=True, encoding='utf-8')
    if compiled.returncode:
        raise RuntimeError('diagnostic compilation failed: ' + compiled.stderr)
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    output = docker('run', '--rm', '--network', 'none', '--cpus', '2', '--memory', '4g', '--memory-swap', '4g',
        '--mount', f'type=bind,source={snapshot.resolve()},target=/snapshot,readonly',
        '--mount', f'type=bind,source={JAR.resolve()},target=/plugin.jar,readonly',
        '--mount', f'type=bind,source={classes.resolve()},target=/diagnostic,readonly',
        '--entrypoint', 'java', IMAGE, '-Xms256m', '-Xmx2g', '--class-path',
        '/application/BOOT-INF/classes:/application/BOOT-INF/lib/*:/plugin.jar:/diagnostic',
        'M702AuditDiagnostic', '/snapshot/audit.json')
    (PRIVATE / ('audit-diagnostic-' + stamp + '.log')).write_text(output, encoding='utf-8', newline='\n')
    lines = [line[len('M702_RESULT='):] for line in output.splitlines() if line.startswith('M702_RESULT=')]
    assert len(lines) == 1
    report = json.loads(lines[0])
    report.update(runId=environment['runId'], image=IMAGE, sourceSnapshot=snapshot.name, businessEnvironmentStopped=True)
    assert report['processors'] == 2 and report['maxHeapBytes'] == 2 * 1024 ** 3
    write(ROOT / 'docs/delivery/evidence' / ('m7-02-audit-diagnostic-' + stamp + '.json'), report)
    print('PASS offline audit diagnostic', [(row['events'], row['total']['medianMs']) for row in report['results']])


if __name__ == '__main__':
    run()
