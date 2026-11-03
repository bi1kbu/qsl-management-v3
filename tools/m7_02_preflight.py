"""Read-only environment inventory before choosing the M7-02 load profile."""

from datetime import datetime, timezone
import hashlib
import json
import subprocess

from m0_recovery import IMAGE, SOURCE, docker
from m0_smoke import ROOT
from m6_05_lifecycle import target
from m6_05_recovery import write


def run():
    copy = target()
    engine = json.loads(docker('info', '--format', '{{json .}}'))
    powershell = (
        '[Console]::OutputEncoding=[System.Text.UTF8Encoding]::new(); '
        '$cpu=Get-CimInstance Win32_Processor; $os=Get-CimInstance Win32_OperatingSystem; '
        '@{processors=@($cpu|Select-Object Name,NumberOfCores,NumberOfLogicalProcessors); '
        'totalMemoryKiB=$os.TotalVisibleMemorySize; freeMemoryKiB=$os.FreePhysicalMemory} '
        '| ConvertTo-Json -Depth 4 -Compress'
    )
    host = subprocess.run(['powershell.exe', '-NoProfile', '-Command', powershell],
                          capture_output=True, encoding='utf-8', check=True)
    containers = []
    for name in (SOURCE, copy['container']):
        raw = json.loads(docker('inspect', name))[0]
        limits = raw['HostConfig']
        containers.append({
            'name': name, 'image': raw['Config']['Image'], 'state': raw['State']['Status'],
            'startedAt': raw['State']['StartedAt'],
            'limits': {key: limits[key] for key in (
                'Memory', 'MemorySwap', 'NanoCpus', 'CpuQuota', 'CpuPeriod', 'CpusetCpus')},
            'javaEnvironment': [entry for entry in raw['Config']['Env'] if entry.split('=', 1)[0]
                                in ('JVM_OPTS', 'JAVA_VERSION', 'JAVA_TOOL_OPTIONS')],
            'sample': json.loads(docker('stats', '--no-stream', '--format', '{{json .}}', name)),
        })
    runtime = subprocess.run(['docker', 'exec', copy['container'], 'java', '-version'],
                             capture_output=True, encoding='utf-8', check=True)
    jar = ROOT / 'build/libs/qsl-management-3.0.0-m6.5.0.jar'
    stamp = datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    report = {
        'stage': 'M7-02 preflight', 'recordedAt': stamp, 'loadTestExecuted': False,
        'host': json.loads(host.stdout),
        'docker': {key: engine[key] for key in (
            'NCPU', 'MemTotal', 'Architecture', 'OperatingSystem', 'KernelVersion', 'ServerVersion')},
        'image': IMAGE, 'containers': containers,
        'runtimeVersion': (runtime.stdout + runtime.stderr).strip(),
        'artifact': {'filename': jar.name, 'sha256': hashlib.sha256(jar.read_bytes()).hexdigest()},
        'uiDependencies': json.loads((ROOT / 'ui/package.json').read_text(encoding='utf-8'))['dependencies'],
        'pendingDecisions': ['isolated environment and resource profile', 'QSO scale', 'concurrent workload'],
    }
    path = ROOT / 'docs/delivery/evidence' / ('m7-02-preflight-' + stamp + '.json')
    write(path, report)
    print('PASS read-only preflight:', path.name, flush=True)


if __name__ == '__main__':
    run()
